# The app relies on Android framework media APIs. Keep rules are deliberately
# minimal so release builds remain small and R8 can remove unused code.

# ONNX Runtime resolves these types by name from JNI.
-keep class ai.onnxruntime.** { *; }
