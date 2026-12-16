# AndroidFly Live implementation plan

## Acceptance criteria

1. Keep Local and reviewed Realtime available. Let the user choose a provider, an app and whether spoken feedback is enabled before the microphone and visual session start.
2. Show the target and destination, scope the session to that app and always expose Stop. Capture a fresh image on demand and when verifying an action. Prefer the Android 14+ per-window capture API so notifications and the control overlay stay out of frames. Use explicitly authorized MediaProjection where window capture is unavailable.
3. Negotiate one two-way WebRTC connection. Receive speech events continuously, suspend dispatch at speech onset and discard outstanding proposals. Let a new spoken turn pause, resume, stop, answer or redirect the task. End on lock, provider change, capture revocation or expiry.
4. Ask the multimodal model for one typed proposal based on the fresh image, optional control hints and recent verified steps. Map supported coordinates inside the app, recheck the target and verify the resulting screen before continuing. Run ordinary navigation without step prompts. Require review for uncertain and consequential actions. Hand off protected or credential screens.
5. Cover protocol, capture, action policy, stale results, interruption races, provider choice and UI in unit and emulator tests. Test on Xiaomi using Clock with an approved in-memory OpenAI session. Record physical results separately from simulations, including any failures. Stop the helper, microphone and capture after testing.

## Components

The engine owns typed live decisions, the session loop, provider adapters and local policy. The Android app owns scoped window images, gestures, notification and audio lifetime, consent and floating controls. The USB helper continues to relay WebRTC negotiation only. The existing reviewed task runner retains its own policy.

## References

- [Realtime conversations, image inputs, tools and interruptions](https://developers.openai.com/api/docs/guides/realtime-conversations/)
- [Voice activity detection](https://developers.openai.com/api/docs/guides/realtime-vad/)
- [Android window screenshots](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))
- [MediaProjection consent and resource management](https://developer.android.com/media/grow/media-projection)
- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
