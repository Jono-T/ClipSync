# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# --- ClipBridge ---
# Firestore maps documents onto these classes by reflection (also annotated @Keep).
-keep class com.example.data.ClipboardItem { *; }
-keep class com.example.data.SyncDevice { *; }

# Shizuku binder/AIDL classes and the hidden-API bypass are reached via reflection and binder
# transactions; keep them intact.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**

# Keep line numbers so release crash reports are readable.
-keepattributes SourceFile,LineNumberTable
