-keep class com.sanepo.download.model.** { *; }
-keep class com.sanepo.download.engine.** { *; }
-keep class com.sanepo.download.service.** { *; }
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.databind.**
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
