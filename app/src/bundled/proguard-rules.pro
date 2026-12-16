# JNI resolves config fields and result constructors by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# The optimized APK is exercised directly by PreviewNativeTest.
-keep class dev.androidfly.voice.SenseVoiceTranscriber {
    public <init>(android.content.Context);
    public java.lang.String decode(float[], java.lang.String);
}
