# ONNX Runtime (JNI bridge + Java API surface).
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# ML Kit / Play Services Tasks used through the coroutine `await()` bridge.
-keep class com.google.android.gms.internal.mlkit_vision_text** { *; }
-dontwarn com.google.android.gms.**

# Keep our own model/data classes so reflection-free but obfuscation-safe.
-keep class com.aksonocr.scan.domain.** { *; }
