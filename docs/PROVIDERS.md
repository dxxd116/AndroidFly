# Realtime providers

Open the mode menu beside the microphone. Choose **OpenAI Realtime** or **Custom WebRTC** to activate a saved profile. If a profile needs configuration, the app opens its editor. **Provider settings** opens the selected profile for editing. Both profiles keep their own model and connection settings.

| OpenAI Realtime | Custom WebRTC | Review in another app |
| --- | --- | --- |
| ![OpenAI connection choices with USB Mac selected](screenshots/openai-key-options.png) | ![Custom endpoint settings](screenshots/custom.png) | ![A proposed tap in Clock](screenshots/review.png) |

## OpenAI Realtime

AndroidFly uses the [OpenAI WebRTC flow](https://developers.openai.com/api/docs/guides/realtime-webrtc). Its initial model ID is `gpt-realtime-2.1`. You can change the ID to one available to your project. Using the service requires access to the OpenAI API.

Under **OpenAI connection**, choose how to connect.

- **API key** is selected by default. Save your key once to use this phone on its own.
- **[USB Mac](OPENAI-USB.md)** keeps your key on a paired Mac. Connect the phone to that Mac when you start a call.

### Save a personal API key

1. Open **Settings → Model provider → OpenAI Realtime → API key**. Use a [project API key](https://platform.openai.com/api-keys) dedicated to this phone. Type or paste it in **OpenAI API key** on the phone. Never send it in chat or include it in a command, model name or URL.
2. Leave the model at `gpt-realtime-2.1` or choose a Realtime model available to your project. Optional **Test connection** checks this entry without storing it. Each test creates a separate session that can incur API charges. It sends no microphone audio or screen content.
3. Tap **Save key & use OpenAI**. Future voice, text and [Live](LIVE.md) sessions use the saved key. Restarting the app restores this provider if it was active, without starting a call. Switching the command box to **Local** keeps it local on restart. You can select the saved profile again at any time.
4. Return to **API key** to see **Saved on this phone**. **Replace** opens an empty, masked field. Testing a replacement or dismissing it leaves the saved key unchanged. **Remove → Remove key** deletes the local copy. To invalidate the key at OpenAI, [revoke it in your project](https://platform.openai.com/api-keys). Removing it from the phone does not revoke it.

**Security tradeoff.** [OpenAI recommends keeping API keys on a backend](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety). Use phone storage only on your own trusted device. A malicious keyboard, clipboard tool, accessibility service or compromised device can expose or use a key. Anyone able to operate the unlocked app could spend your API credits. If the phone is lost, revoke the key.

AndroidFly stores AES-256-GCM ciphertext in app-private no-backup storage. The encryption key is non-exportable through [Android Keystore](https://developer.android.com/privacy-and-security/keystore). The settings page masks input, disables screen capture on the API key tab and never displays a saved value. The [signaling client](../engine/src/main/kotlin/dev/androidfly/engine/realtime/HttpsSignaling.kt) reads the key at call setup to send the authorization header to the fixed [OpenAI Realtime calls endpoint](https://developers.openai.com/api/reference/resources/realtime/subresources/calls/methods/create/). It sends the offer and selected model in one multipart request and refuses redirects. Custom endpoints and the USB Mac connection cannot request this saved key.

### Try a voice command

Start with an empty command box, tap the microphone and review the provider notice. Try “Open Clock, select World Clock, then select Stopwatch.” Tap **Finish**, check the draft and tap **Run**. Review each request to share the current app and each proposed tap. The final tab should be Stopwatch, with no timer started or alarm changed. For hands-free navigation and interruptions, see [Live control](LIVE.md).

## Custom WebRTC

Configure an HTTPS endpoint that accepts a client offer and returns an SDP answer. The caller gathers ICE candidates and submits one offer. There is no separate trickle-ICE channel. The server must provide reachable candidates. Choose the signaling format your provider supports.

| Setting | What is sent |
| --- | --- |
| WebRTC endpoint | An HTTPS POST with redirects disabled. The optional literal `{model}` in a path or query is replaced with the encoded model ID. |
| Raw SDP | The UTF-8 offer is the entire request body with media type `application/sdp`. A fixed URL can select a model server-side. Otherwise use a template such as `https://voice.example.org/calls?model={model}`. |
| Multipart | Two form parts named `sdp` and `session`. The session is `{"type":"realtime","model":"…"}`. |
| Bearer token | An optional `Authorization: Bearer …` header for this endpoint only. Editing the endpoint clears this draft credential. |
| Data channel label | One client-created ordered reliable text channel, initially `oai-events`. |
| Successful answer | A 2xx response with a raw SDP body beginning with `v=0`. |

**Test connection** creates and closes a session. It validates signaling, native negotiation and the session configuration acknowledgement. It uses no microphone, user request or app labels. It cannot establish that an LLM will interpret a given command correctly.

### Reviewed command contract

The built-in [event adapter](../engine/src/main/kotlin/dev/androidfly/engine/realtime/RealtimeEvents.kt) follows OpenAI's [client events](https://developers.openai.com/api/reference/resources/realtime/client-events) and [server events](https://developers.openai.com/api/reference/resources/realtime/server-events).

1. The provider sends `session.created`. The client sends `session.update` with text output and disabled input turn detection. The provider acknowledges with `session.updated`. Model selection happens at call creation.
2. For voice, the [WebRTC peer](../app/src/main/java/dev/androidfly/rtc/AndroidRealtimePeer.kt) adds a disabled microphone track before creating the offer. The recorder stays off until `input_audio_buffer.cleared`. **Finish** disables the track, stops capture, commits the buffer and waits for `input_audio_buffer.committed`. A text-only `response.create` references that speech item and asks for a transcript. It becomes an editable draft. Cancel, leaving the editor and switching providers release the microphone.
3. After **Run** and the user's sharing decision, each planning call uses a separate `response.create` with `conversation: "none"`, explicit input and a unique `metadata.request_id`. The provider must echo that metadata on the completed `response.done` event. The OpenAI profile requests a single `propose_action` function call. The reviewed Custom WebRTC profile expects a single assistant message with one `output_text` part. Streaming deltas cannot trigger actions.
4. The tool arguments or text must contain one JSON decision as specified by [ScreenPlanner](../engine/src/main/kotlin/dev/androidfly/engine/model/ScreenPlanner.kt). An example is `{"type":"tap","target_id":"e3"}`. IDs come from that observation. The app rejects arbitrary coordinates, unknown IDs, extra keys and multiple actions. Text to enter must appear literally in the user's instruction.
5. The phone rechecks the target and applies its own review rules. A provider cannot approve a step. The connection closes when the task completes, is replaced, fails, or is stopped.

### Live control contract

[Live control](LIVE.md) uses the selected profile and signaling configuration. The [Live adapter](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRealtime.kt) needs a multimodal endpoint that supports [Realtime conversations](https://developers.openai.com/api/docs/guides/realtime-conversations/) and [server voice activity detection](https://developers.openai.com/api/docs/guides/realtime-vad/).

- Acknowledge `session.update` with `session.updated` and confirm `server_vad` with `create_response: false`. The app schedules responses and cancellations itself. Acknowledge the initial input buffer clear before recording begins.
- Supply `input_audio_buffer.speech_started` and `input_audio_buffer.committed` with matching item IDs. The app references the committed audio to transcribe that turn. Speech onset suspends actions before transcription.
- The OpenAI profile uses near-field noise reduction and a speech threshold of 0.55. It includes the spoken goal's [audio item reference alongside a new visual message](https://developers.openai.com/api/docs/guides/realtime-conversations/) for each step. Typed goals have no audio reference. A short stop transcript can cause an additional audio-only check that has no tools or app image. These requests can use additional credits. Custom WebRTC retains the 0.45 threshold and the transcript-based visual request format.
- Accept explicit out-of-conversation requests with one inline JPEG, text context, redacted control hints, recent verified steps and a forced `propose_action` tool. Return the request metadata, a response ID, and a single completed function call. Its `choice` must appear in the map supplied with that exact observation. A named tap has only one field, for example `{"choice":"tap_e17"}`. The tool enum changes on each observation. The provider supplies parameters only for choices such as typing, pixel gestures or returning an answer. The [visual protocol](../engine/src/main/kotlin/dev/androidfly/engine/live/VisualProtocol.kt) defines the exact supported arguments. A malformed result gets one retry. It never becomes an Android action.
- Support cancellation by response ID. With spoken responses enabled the endpoint must also support audio output, playout events and clearing queued output. Disabling spoken feedback leaves the input microphone active.

The speech and video workers share one WebRTC connection. The speech worker owns provider events and the data channel. The video worker prepares the JPEG and the visual request. A new speech turn can retire an unfinished visual request before it is sent. Configure another provider in the same settings screen. It does not require a second video endpoint.

**Test connection** checks the basic configuration used by reviewed commands. Use a harmless Live test to establish image, tool, continuous speech and interruption support. The built-in custom profile handles OpenAI-compatible events. A provider with another dialect can implement [LiveModel](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveTypes.kt) and be selected through `LiveModelFactory` in [LiveForegroundService](../app/src/main/java/dev/androidfly/live/LiveForegroundService.kt). The session loop, Android input checks and review policy remain local.

For a reviewed-command provider with a different wire dialect, implement [Signaling](../engine/src/main/kotlin/dev/androidfly/engine/realtime/Realtime.kt) for call creation and [RealtimeEvents](../engine/src/main/kotlin/dev/androidfly/engine/realtime/RealtimeEvents.kt) for the event mapping. Wire the configured adapters in [FlyApp.session](../app/src/main/java/dev/androidfly/FlyApp.kt). A different session lifecycle can implement `TextExchange` and its own voice flow. Keep model output behind the screen planner and task runner. No transport needs a reference to the accessibility service.

## Troubleshooting

- If the app cannot read a saved key, unlock the phone and retry. If it stays unavailable, use **Replace**. For access denied, check the key’s status, project access and selected model before replacing it.
- If **USB Mac** stops connecting, open its settings and [pair the Mac again](OPENAI-USB.md).
- If HTTPS succeeds but negotiation times out, check network access to the provider's media candidates, data-channel label, offer format and support for an ordered text channel.
- If a custom endpoint connects but rejects requests, compare its events and response metadata with the contract above. A WebSocket-only API needs a WebRTC gateway or a different transport.
- If app controls are missing, check that the device is unlocked, AndroidFly shows **Ready**, and the target app exposes accessible labels. The provider sees a filtered subset. Tap **Stop** to take over.
