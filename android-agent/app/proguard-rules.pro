# ProGuard / R8 rules for SilentExec Android
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# kotlinx.serialization
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers class kotlinx.serialization.json.** { *; }
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

# JNI native methods & callbacks
-keepclasseswithmembernames class com.silentexec.android.nlp.OnDeviceLlamaEngine {
    native <methods>;
}
-keep class com.silentexec.android.nlp.OnDeviceLlamaEngine$TokenCallback { *; }
# Experimental Whisper native symbols and exact JNI cancellation callback.
-keep class com.silentexec.android.voice.WhisperSmallNative { *; }
-keep class com.silentexec.android.voice.DictationCancellation {
    boolean isCancelled();
}

# Shizuku, LiteRT-LM, ML Kit, PdfBox
-dontwarn dev.rikka.shizuku.**
-keep class dev.rikka.shizuku.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.bouncycastle.**
