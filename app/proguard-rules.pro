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
-dontwarn com.google.mlkit.**
-dontwarn com.google.zxing.**
-dontwarn javax.annotation.**
