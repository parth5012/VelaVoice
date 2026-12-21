# sherpa-onnx JNI constructs and calls these classes from native code
# (e.g. GeneratedAudio(float[], int) is instantiated by OfflineTts.generate).
# R8 must not strip or rename them, or the JNI lookup fails at runtime with
# NoSuchMethodError. The package is small (~550 KB of classes).
-keep class com.k2fsa.sherpa.onnx.** { *; }
