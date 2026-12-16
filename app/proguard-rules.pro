# WebRTC's native library looks up Java classes, fields and callback methods through JNI.
-keep class org.webrtc.** { *; }
# JNI_OnLoad in the SDK also resolves Chromium's generated JNI Zero helpers by name.
-keepclasseswithmembers class org.jni_zero.** {
    @org.jni_zero.CalledByNative <methods>;
}
