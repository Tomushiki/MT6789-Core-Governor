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

# ---------------------------------------------------------------------------------------------------------------
# CoreGovernor v5.0.3 (R8)
#
# 1. Root helpers. These classes are started BY NAME from a root shell (`CLASSPATH=<apk> app_process ... <class>`),
#    so nothing in the app ever calls their main(). Without these rules R8 sees them as unused and removes main().
#    The names are also matched as text (process list, LmkdProtocol.DAEMON_CLASS, ProtectionCommands.FPS_DAEMON_ARG).
#    HelperEntryPointsTest checks that these rules and the real classes stay in step.
-keep class com.example.root.FastWriterMain {
    public static void main(java.lang.String[]);
}
-keep class com.example.governor.LmkdDaemon {
    public static void main(java.lang.String[]);
}
-keep class com.example.governor.FpsDaemon {
    public static void main(java.lang.String[]);
}

# 1b. v5.2.0: the LSPosed module entry class is only loaded by name (assets/xposed_init), so R8 would drop it.
-keep class com.example.xposed.KeepAliveHook { *; }
-dontwarn de.robv.android.xposed.**

# 2. No renaming. Settings, history and session files store enum names and the code looks classes up by name
#    (valueOf, class names in shell commands, log text), so every class, method and field keeps its name.
#    R8 still removes unused code and unused resources and optimizes what is left.
-dontobfuscate

# 3. Keep file and line numbers in crash traces.
-keepattributes SourceFile,LineNumberTable
