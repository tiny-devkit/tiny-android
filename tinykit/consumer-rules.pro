-keep class uniffi.tiny_host_core_ffi.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class com.tinydevkit.tinykit.skyline.** { *; }
-keep class com.tinydevkit.tinykit.service.V8Native { *; }
-keep interface com.tinydevkit.tinykit.service.V8NativeCallback { *; }
-keep class * implements com.tinydevkit.tinykit.service.V8NativeCallback { *; }
-keep class io.flutter.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn com.sun.jna.**
-dontwarn java.awt.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn com.google.android.play.core.**
