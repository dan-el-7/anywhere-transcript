# Keep JNI entry points and everything native code calls back into
# (WhisperEngine, HtpWhisper, QNN cancel checks, progress callbacks).
-keep class com.anywhere.transcript.engine.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ONNX Runtime looks up its Java classes from native code
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
