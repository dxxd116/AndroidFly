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
- The OpenAI profile uses near-field noise reduction and a speech threshold of 0.55. It includes the spoken goal’s [audio item reference](https://developers.openai.com/api/docs/guides/realtime-conversations/) with the app choice and each visual decision. Typed goals have no audio reference. A short stop transcript can cause an additional audio-only check that has no tools or app image. These requests can use additional credits. Custom WebRTC retains the 0.45 threshold and transcript-based app and visual requests.
- Accept out-of-conversation requests with a forced `propose_action` tool. App choices contain text and no image. Screen choices contain one inline JPEG, text context, a filtered accessibility tree and recent verified steps. Return the request metadata, a response ID, and a single completed function call. Its `choice` must appear in the map supplied with that exact observation. A named tap has only one field, for example `{"choice":"tap_e17"}`. The tool enum changes on each observation. The provider supplies parameters only for choices such as typing, pixel gestures or returning an answer. The [visual protocol](../engine/src/main/kotlin/dev/androidfly/engine/live/VisualProtocol.kt) defines the exact supported arguments. A malformed result gets one retry. It never becomes an Android action.
- Support cancellation by response ID. With spoken responses enabled the endpoint must also support audio output, playout events and clearing queued output. Disabling spoken feedback leaves the input microphone active.

#### Choosing an app

[LiveAppProtocol](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveAppProtocol.kt) sends `mode: "choose_app"` before the first launch or when the screen model requests another app. Once an app is selected, new instructions start with its screenshot and tree. Its `choices` map contains all eligible launcher display names keyed by temporary IDs, plus `ask` and, when an app is already selected, `use_screen`. The package mapping stays on the phone. The model should infer the most suitable app from the task in any language. An app name in an instruction can also be a search term or part of a negation.

- To open the offered app, return only its ID, such as `{"choice":"app_7"}`. Never supply a package name or intent.
- To keep working in the current app, return `{"choice":"use_screen"}` when offered.
- To clarify an ambiguous request, return a short question such as `{"choice":"ask","question":"Which browser should I use?"}`. The next choice can include `previous_goal` and `previous_question`.
- A screen decision can return `{"choice":"choose_app"}` when the user requested another app as part of the same task. AndroidFly then issues an image-free choice with `next_app_for_remaining_steps`, the current app and verified steps. The screen decision cannot launch an app directly.

Each selection can consume an additional response on the same WebRTC connection. A missing or invalid choice gets one retry. An interruption invalidates the previous request. The **Apps** picker overrides a pending choice locally and resumes listening with a fresh task. If an unusually large app list exceeds the event limit, pick manually. The provider can then keep using the current app or ask for another manual pick.

#### One observation per screen decision

Each screen request carries one current `input_image` beside `input_text`. The `accessibility_tree.roots` array lists root IDs. The `children` object maps each parent ID to its child IDs. Node details live in `controls` and include visible labels, normalized bounds, widget type when available, and state. `truncated` flags a size limit. A node can be context only. Only the actions in `choices` can be proposed. IDs apply to this observation alone.

With an empty tree, `roots` and `controls` are empty arrays and `children` is an empty object. Use the screenshot to choose a point such as `{"choice":"tap_at","x":420,"y":310}` or a swipe. Coordinates run from 0 to 1000 on both axes relative to the image. The phone can request approval for an unidentified control.

The optional arrays `frame.unavailable_regions` and `frame.masked_regions` contain rectangles in normalized `[left,top,right,bottom]` coordinates. Avoid covered areas. Privacy redactions can hide input text even where a field is accessible. A rectangle alone does not identify a control or authorize an action.

After a missed image tap, the next screen request includes `tap_feedback`. Each entry contains the original normalized `x` and `y` and one `outcome`. A `covered` point received no input. For `no_visible_change`, Android accepted the tap but the phone could not verify an effect. Inspect the new image and tree and choose one next action. The failed point earns no entry in `verified_steps`. A different point requires new approval. Editing and sending have separate checks and never enter this retry path.

#### Drafts and replies during review

A reply to a screen question returns to that screen decision with `original_task` and recent `user_replies` when they fit. App-choice questions return to the app chooser. New instructions can redirect the task.

- `draft_e17` for a visible Android editor and `draft_focused` for a verified focused input connection require `choice`, `recipient` and `text`. The recipient must match the visible title. Ordinary `type_e17` requires literal user input.
- A purpose such as an afternoon greeting is enough for the provider to compose wording. The phone offers `text` and `recipient` together only for drafting. Without a text action the tool omits both fields. A generic `type_e` action still requires literal text.
- After readback the provider must select a named Android Send control or, for a visual editor, return exactly `{"choice":"review_send"}`. This choice requires a verified draft and a single visible Send label next to the focused input. It takes no coordinates, message, recipient or approval flag. The phone opens voice review and checks the label, conversation and exact draft again before dispatch. The retired `send_at` proposal is rejected.
- With `draft_ready`, a request to change the wording takes priority. Provide the entire revised message in one proposal. A follow-up may include `previous_proposal`, the provider’s own previous wording for the verified draft. The phone checks that the field still holds that exact draft before replacing it. For an unchanged draft already ready to send, the named Send choice still opens the local review. A tool call cannot approve it.
- For a voice review, return one plain text token from `APPROVE`, `DECLINE`, `CHANGE` or `UNCLEAR` in a separate tool-free response. OpenAI receives only the new audio item as input. Custom WebRTC receives a JSON text input with `mode` set to `review_reply`, the transcribed `reply` and a Boolean `sending`. The phone also checks the transcript for explicit agreement. An ambiguous response, timeout or expired review cannot authorize the operation.

#### Choosing a website in Chrome

A supported site adds `open_website` to the same screenshot and tree decision as every other control. The model decides whether the user wants to visit that site.

For `open_website`, AndroidFly obtains the destination from the current instruction and checks the address locally. The optional `requested_website_visible` flag tells the model whether the requested site matches the displayed document. The model should inspect the page before reporting completion. Chrome’s native address field can have the role `address_bar`, with its contents withheld.

The speech and video workers share one WebRTC connection. The speech worker owns provider events and the data channel. The video worker prepares the JPEG and the visual request. A new speech turn can retire an unfinished visual request before it is sent. Configure another provider in the same settings screen. It does not require a second video endpoint.

**Test connection** checks the basic configuration used by reviewed commands. Use a harmless Live test to establish image, tool, continuous speech and interruption support. The built-in custom profile handles OpenAI-compatible events. A provider with another dialect can implement [LiveModel](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveTypes.kt) and be selected through `LiveModelFactory` in [LiveForegroundService](../app/src/main/java/dev/androidfly/live/LiveForegroundService.kt). The session loop, Android input checks and review policy remain local.

For a reviewed-command provider with a different wire dialect, implement [Signaling](../engine/src/main/kotlin/dev/androidfly/engine/realtime/Realtime.kt) for call creation and [RealtimeEvents](../engine/src/main/kotlin/dev/androidfly/engine/realtime/RealtimeEvents.kt) for the event mapping. Wire the configured adapters in [FlyApp.session](../app/src/main/java/dev/androidfly/FlyApp.kt). A different session lifecycle can implement `TextExchange` and its own voice flow. Keep model output behind the screen planner and task runner. No transport needs a reference to the accessibility service.

## Troubleshooting

- If the app cannot read a saved key, unlock the phone and retry. If it stays unavailable, use **Replace**. For access denied, check the key’s status, project access and selected model before replacing it.
- If **USB Mac** stops connecting, open its settings and [pair the Mac again](OPENAI-USB.md).
- If HTTPS succeeds but negotiation times out, check network access to the provider's media candidates, data-channel label, offer format and support for an ordered text channel.
- If a custom endpoint connects but rejects requests, compare its events and response metadata with the contract above. A WebSocket-only API needs a WebRTC gateway or a different transport.
- If app controls are missing, check that the device is unlocked, AndroidFly shows **Ready**, and the target app exposes accessible labels. The provider sees a filtered subset. Tap **Stop** to take over.
