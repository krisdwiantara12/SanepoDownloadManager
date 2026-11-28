-keep class com.sanepo.download.model.** { *; }
-keep class com.sanepo.download.engine.** { *; }
-keep class com.sanepo.download.service.** { *; }
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
