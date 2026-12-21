# Preserve Xposed / LSPosed / LSPatch / FPA entry point
-keep class com.dyclean.searchmid.hook.XposedEntry { *; }

# Preserve BridgeContentProvider for non-root / LSPosed cross-process config and log sync
-keep class com.dyclean.searchmid.provider.BridgeContentProvider { *; }

# Preserve DexKit JNI bridges and native callbacks
-keep class org.luckypray.dexkit.** { *; }

# Preserve host runtime, memory guard & comment live-photo merger entry points
-keep class com.dyclean.searchmid.hook.** { *; }
-keepclassmembers class * {
    native <methods>;
}
-keep class com.dyclean.searchmid.hook.HostRuntime { *; }
-keep class com.dyclean.searchmid.hook.MemoryGuardEngine { *; }
-keep class com.dyclean.searchmid.hook.MemoryGuardEngine$* { *; }
-keep class com.dyclean.searchmid.hook.PerfTurboEngine { *; }
-keep class com.dyclean.searchmid.hook.PerfTurboEngine$* { *; }
-keep class com.dyclean.searchmid.hook.AiKillerEngine { *; }
-keep class com.dyclean.searchmid.hook.AiKillerEngine$* { *; }
-keep class com.dyclean.searchmid.hook.ExtremeMemSlimmer { *; }
-keep class com.dyclean.searchmid.hook.ExtremeMemSlimmer$* { *; }
-keep class com.dyclean.searchmid.model.** { *; }
-keep class com.dyclean.searchmid.hostui.** { *; }
-keep class com.douplus.lite.Config { *; }
-keep class com.douplus.lite.hook.** { *; }
-keep class com.douplus.lite.ui.** { *; }
-keep class com.douplus.lite.save.** { *; }

# Ignore compileOnly Xposed API warnings
-dontwarn de.robv.android.xposed.**
-dontwarn android.app.AndroidAppHelper

-keepattributes *Annotation*,Signature,InnerClasses
