-keep class dev.cplusdroid.screenshot.ScrollCaptureApp { *; }
-keep class dev.cplusdroid.screenshot.ScrollCaptureService { *; }
-keep class dev.cplusdroid.screenshot.LongScreenshotTileService { *; }
-keep class dev.cplusdroid.screenshot.RegionScreenshotTileService { *; }
-keep class dev.cplusdroid.screenshot.ScreenshotActionReceiver { *; }
-keep class dev.cplusdroid.screenshot.LongCropView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class dev.cplusdroid.screenshot.RegionSelectionView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class dev.cplusdroid.screenshot.ColorWheelView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static *** bind(android.view.View);
    public static *** inflate(android.view.LayoutInflater);
}
-keep class dev.cplusdroid.screenshot.NativeStitchBridge { *; }
-keep class dev.cplusdroid.screenshot.PrivilegedCaptureUserService { *; }
-keep class dev.cplusdroid.screenshot.PrivilegedRootMain {
    public static void main(java.lang.String[]);
}
-keep class dev.cplusdroid.screenshot.TouchInjector { *; }
-keep class dev.cplusdroid.screenshot.IPrivilegedCapture** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn com.google.zxing.**
-dontwarn javax.annotation.**
