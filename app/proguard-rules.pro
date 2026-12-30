# TinyKit runtime keep rules are propagated via :tinykit consumer-rules.pro.
-keep class com.tinydevkit.tinykit.service.V8Native { *; }
-keep interface com.tinydevkit.tinykit.service.V8NativeCallback { *; }
-keep class * implements com.tinydevkit.tinykit.service.V8NativeCallback { *; }
