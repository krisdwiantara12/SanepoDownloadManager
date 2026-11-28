-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,JavascriptInterface

-keep class com.sanepo.download.model.** { *; }
-keep class com.sanepo.download.engine.** { *; }
-keep class com.sanepo.download.service.** { *; }

-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.** { *; }

-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**
-dontwarn java.nio.file.**
-dontwarn javax.lang.model.**
-dontwarn org.w3c.dom.**

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
