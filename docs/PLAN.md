# AndroidFly implementation plan

The [starting repository](https://github.com/dxxd116/AndroidFly/tree/7d89f3a558d6fcde1bacde9baecfb4842cba9186) contained only a license and ignore rules. The product reference is [Meet Skydive](https://openai.com/index/meet-skydive/) and [its user guide](https://help.openai.com/en/articles/20001745-using-skydive-on-your-mac). This is an independent Android implementation.

## Design

1. Build a native Kotlin app and a testable JVM engine. Compose provides an editable command surface, permission setup, examples, a short in-memory activity log and preferences. Reuse that surface above another app. Voice recognition starts only on demand and returns an editable transcript.
2. Resolve a bounded sequence of English or Chinese local commands, including launching apps, following labels, typing, searching, scrolling, navigation and pointing. Allow a separate opt-in model to propose one constrained action at a time for free-form instructions. Use the same typed actions, verification and stop controls for both.
3. Use an Android accessibility service as the assistive control layer. Read the foreground accessibility tree on demand, react to changes, validate targets against fresh state and watch the results. Prefer semantic actions, restrict gestures and avoid raw coordinate commands. Use screen semantics in place of Skydive's continuous video/audio inference. No root, ADB, permanent recording or desktop connection is required in use.
4. Keep the user in control. Show progress and highlights over the app, allow pause, redirect, stop and manual takeover. Handle sensitive actions, password fields, changes of app, inaccessible screens, stale targets, timeouts and repeated actions explicitly. Do not keep transcripts or screen content on disk. Make any data sent to a model explicit.
5. Validate domain behavior and failure paths on the JVM. Build, lint and exercise the APK on an isolated emulator, checking real app state as well as the assistant's status. Record exact limits of speech, model and physical-device verification.

## Implementation boundaries

The root owns the shared contracts, Gradle project, orchestration, safety checks, interface, integration and final QA. Separate contributors own local parsing, the Android accessibility driver, model transport and decoding, and speech recognition, including focused tests. Shared schemas and configuration change centrally.

## Realtime provider revision

OpenAI Realtime is the initial live provider. The phone can switch to a custom HTTPS WebRTC endpoint. Split provider settings and authentication, HTTPS SDP exchange, native peer and microphone, event protocol, and the screen planner so a different signaling or event adapter never needs Android control privileges. Keep local speech and local actions available without a provider.

The phone uses the [OpenAI Realtime WebRTC flow](https://developers.openai.com/api/docs/guides/realtime-webrtc) with a saved personal API key or a paired Mac. A custom service can accept plain SDP or multipart SDP and session data. OpenAI-compatible JSON events run over the negotiated data channel. A live microphone is explicitly started, committed or canceled in the composer. Typed commands require no microphone permission. The session is owned by one request, and is closed on completion or interruption.
