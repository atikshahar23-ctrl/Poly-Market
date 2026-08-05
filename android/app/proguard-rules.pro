# ML Kit ships its models via reflection-loaded classes.
-keep class com.google.mlkit.** { *; }
# OkHttp's optional platform integrations are absent at runtime.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
