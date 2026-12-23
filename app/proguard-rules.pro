-keep class com.yifeplayte.gboardwetype.hook.MainHook { <init>(); }
-keep class com.yifeplayte.gboardwetype.hook.hooks.** {
    <init>();
    *;
}
-keepattributes RuntimeVisibleAnnotations
-dontwarn androidx.window.extensions.**
-dontwarn androidx.window.sidecar.**

# Parcelable.Creator is looked up reflectively by the framework when restoring saved state.
-keepnames class * implements android.os.Parcelable
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}

-keep class com.yifeplayte.gboardwetype.engine.NativeEngine { *; }
-keep class com.tencent.wetap.business.** { *; }
