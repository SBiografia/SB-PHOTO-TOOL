# The app relies on Android framework media APIs. Keep rules are deliberately
# minimal so release builds remain small and R8 can remove unused code.

# Native inference looks up Java types and methods by name.
-keep class ai.onnxruntime.** { *; }

