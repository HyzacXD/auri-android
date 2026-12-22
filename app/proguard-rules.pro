-keepattributes *Annotation*, InnerClasses, SourceFile, LineNumberTable

# ONNX Runtime's native code looks its Java classes up by name. ML Kit, Compose and kotlinx.serialization bring their own rules.
-keep class ai.onnxruntime.** { *; }
