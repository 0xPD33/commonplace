# Keep annotations and signatures read by JNA (@Structure.FieldOrder) and JNI.
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod

# JNA core runtime (called from libjnidispatch.so via JNI and reflection).
# Native$AWT references desktop AWT types that do not exist on Android.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }

# UniFFI JNA direct mapping (Native.register binds native methods by name).
-keep class uniffi.commonplace_ffi.UniffiLib { *; }

# LiteRT-LM JNI boundary (liblitertlm_jni.so looks up these classes, fields, and callbacks by name).
-keep class com.google.ai.edge.litertlm.LiteRtLmJni { *; }
-keep class com.google.ai.edge.litertlm.LiteRtLmJni$* { *; }
-keep class * implements com.google.ai.edge.litertlm.LiteRtLmJni$JniInferenceCallback { *; }
-keep class * implements com.google.ai.edge.litertlm.LiteRtLmJni$JniMessageCallback { *; }
-keep class com.google.ai.edge.litertlm.LiteRtLmJniException { *; }
-keep class com.google.ai.edge.litertlm.BenchmarkInfo { *; }
-keep class com.google.ai.edge.litertlm.EmbeddingResponse { *; }
-keep class com.google.ai.edge.litertlm.InputData { *; }
-keep class com.google.ai.edge.litertlm.InputData$* { *; }
-keep class com.google.ai.edge.litertlm.SamplerConfig { *; }
-keep class com.google.ai.edge.litertlm.ThinkingConfig { *; }
-keep class com.google.ai.edge.litertlm.RepetitionPenaltyConfig { *; }
-keep class com.google.ai.edge.litertlm.NoRepeatNgramConfig { *; }

# Moonshine JNI boundary (libmoonshine-jni.so looks up these classes and fields by name).
-keep class ai.moonshine.voice.JNI { *; }
-keep class ai.moonshine.voice.SpeakerSpan { *; }
-keep class ai.moonshine.voice.SpeechClip { *; }
-keep class ai.moonshine.voice.TranscriberOption { *; }
-keep class ai.moonshine.voice.Transcript { *; }
-keep class ai.moonshine.voice.TranscriptLine { *; }
-keep class ai.moonshine.voice.TtsChunk { *; }
-keep class ai.moonshine.voice.TtsSynthesisResult { *; }
-keep class ai.moonshine.voice.WordTiming { *; }
