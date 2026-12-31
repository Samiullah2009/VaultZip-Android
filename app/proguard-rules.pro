-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'vz'
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn dev.chrisbanes.haze.**
-dontwarn com.materialkolor.**
-dontwarn com.valentinilk.shimmer.**
-keep class androidx.media3.** { *; }
-keep class com.vaultzip.app.player.** { *; }
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
