# Only what is never used is taken out. Names stay as written, so that a diagnostic bundle and a crash
# still say where they happened, and the app's own code stays whole: some of it is reached from a test only.
-dontobfuscate
-keep class com.abdullah.visionbridge.** { *; }

# Called from native code by name.
-keep class ai.onnxruntime.** { *; }
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.**

# kotlinx.serialization generates serializers at compile time.
-keepattributes *Annotation*, InnerClasses, Signature, SourceFile, LineNumberTable
-dontwarn org.conscrypt.**
