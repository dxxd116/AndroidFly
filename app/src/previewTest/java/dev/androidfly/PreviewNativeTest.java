package dev.androidfly;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpCapabilities;

/**
 * Load the exact native library and JNI callbacks that ship in the optimized APK.
 * This platform-only instrumentation requires no test framework in the app under test.
 */
public final class PreviewNativeTest extends Instrumentation {
    private boolean speech;

    @Override public void onCreate(Bundle arguments) {
        speech = arguments != null && "true".equals(arguments.getString("speech"));
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(getTargetContext()).createInitializationOptions()
        );
        PeerConnectionFactory factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
        RtpCapabilities audio;
        try {
            audio = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);
        } finally {
            factory.dispose();
        }
        boolean ready = audio != null && !audio.codecs.isEmpty();
        Bundle result = new Bundle();
        StringBuilder report = new StringBuilder(ready ? "WebRTC native audio ready" : "No WebRTC audio codecs");
        if (speech) {
            try {
                Class<?> type = Class.forName("dev.androidfly.voice.SenseVoiceTranscriber");
                Object asr = type.getConstructor(Context.class).newInstance(getTargetContext());
                Method decode = type.getMethod("decode", float[].class, String.class);
                for (String name : new String[]{"chinese", "english", "settings"}) {
                    float[] audioSamples = sample(name);
                    long started = SystemClock.elapsedRealtime();
                    String transcript = (String) decode.invoke(asr, audioSamples, null);
                    report.append("\n").append(name).append(" (")
                        .append(SystemClock.elapsedRealtime() - started).append(" ms) ").append(transcript);
                    String tokens = transcript.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z一-龥]", "");
                    switch (name) {
                        case "chinese": ready &= tokens.matches("打开时钟(然后)?点击秒表"); break;
                        case "english": ready &= tokens.matches("open(the)?clock(and)?tap(the)?stopwatch"); break;
                        case "settings": ready &= tokens.equals("打开设置"); break;
                    }
                }
            } catch (ReflectiveOperationException | IOException failure) {
                report.append("\n").append(failure).append(" ").append(failure.getCause());
                ready = false;
            }
        }
        result.putString(REPORT_KEY_STREAMRESULT, report.toString());
        finish(ready ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    // PCM fixtures belong to the instrumentation APK only.
    private float[] sample(String name) throws IOException {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try (InputStream input = getContext().getAssets().open(name + ".pcm")) {
            byte[] buffer = new byte[4096];
            int bytes;
            while ((bytes = input.read(buffer)) != -1) pcm.write(buffer, 0, bytes);
        }
        ShortBuffer audio = ByteBuffer.wrap(pcm.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        float[] samples = new float[audio.remaining()];
        for (int i = 0; i < samples.length; i++) samples[i] = audio.get() / 32768f;
        return samples;
    }
}
