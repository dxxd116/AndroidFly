# Live control

Live lets you speak while AndroidFly works in one app. It uses the selected Realtime provider to interpret the request and see the result of each step. You can interrupt a pending action, answer a question or change the goal without returning to the editor.

## Try it in Clock

1. Enable **AndroidFly** in Android accessibility settings. Check that the home page says **Ready**. Live requires Android 10 or newer.
2. Open **Live control**. Select [OpenAI Realtime or Custom WebRTC](PROVIDERS.md). OpenAI accepts a [saved personal key](PROVIDERS.md#save-a-personal-api-key) or a [paired Mac](OPENAI-USB.md). Review the displayed destination and choose **Clock**. Use a test app with no private information.
3. Leave **Starting instruction** empty to speak, or enter the goal now. **Speak responses** controls spoken replies. The microphone stays available for interruptions even if this switch is off.
4. Tap **Start Live** to authorize the session, then grant the requested permissions. Wait for **Listening**. From Stopwatch, try “先到计时，再回到闹钟。” or “Show me times in other cities, then switch to the page for measuring elapsed time.” Wait for both changes and the result. Selecting a tab should leave timing stopped.
5. Try another sequence. During planning or a step preview, say “等一下” or “pause”. Wait for **Paused by voice**, then say “改为选择世界时钟” or “select World Clock instead”. Say “继续” or “resume” to return to an unfinished goal. Say “停止” or “stop” to end Live. The red stop button and the foreground notification can also end the session.

Those phrases are examples. Live asks the model what to do from the current screen. Short session commands can also take a local shortcut after transcription. The **Actions suspended** label means new speech has interrupted the previous work. You can redirect straight away. Wait for **Paused by voice** if you want to keep the original goal for a later resume.

The regular command box remains available for reviewed tasks. It lets you inspect the transcript, edit it and press **Run** before any proposed app action. Prefer that mode when the recognition of a particular word matters.

## Control and privacy

- Live keeps one WebRTC connection open. During listening it streams microphone audio to the selected destination. The starting instruction, app name, on-demand JPEG images, control hints and recent step descriptions may also be sent. Provider charges and data policies apply. No continuous video feed is sent.
- Android 14 and later use accessibility window screenshots. Android 10–13 require Android screen sharing consent. On those versions the app crops the projection to the active window and masks known overlays. A transient overlay Android does not report can still appear. Avoid showing private material.
- AndroidFly masks known editable fields, checks the foreground app and blocks recognized credential screens. Pictures can still include personal content outside tagged controls. The app keeps session frames, conversation and temporary credentials in memory. The Mac helper only handles call setup. Ending the helper prevents new calls but does not terminate existing WebRTC media.
- A spoken pause suspends actions and listens for another instruction. Tapping **Pause** mutes the microphone and suspends image requests until you tap Resume. Android can finish an input it already accepted. Stop cannot undo a completed action.
- Normal navigation can run automatically. Changes such as sending, deleting, adding items and overwriting fields, and taps with unclear labels can require review or handoff. Payment and password screens should be handled directly. Safety checks are heuristic.
- If a direction would repeat an already verified tab in one goal, AndroidFly asks the model to reconsider and can stop to avoid looping. To visit that tab again, give a follow-up instruction.
- Leaving the selected app, locking the screen, changing the provider, revoking projection or disconnecting the service ends the session. The hard limit is five minutes. Idle listening initially lasts one minute and ends 25 seconds after a completed reply. The app limits an instruction to 16 actions and a session to 32.

## How a turn works

1. [LiveForegroundService](../app/src/main/java/dev/androidfly/live/LiveForegroundService.kt) starts a visible session, opens the selected app and waits for the composer to leave. It owns the microphone, capture and notification lifetime.
2. [LiveRealtime](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRealtime.kt) handles audio turns and requests. A local sound detector can suspend work early. A provider speech-start event invalidates outstanding decisions. Only the matching committed audio item is transcribed. Direct stop, pause and resume shortcuts remain available locally. The model can also choose session controls in response to a paraphrase.
3. [LiveRunner](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRunner.kt) reads the current screen. [AppFrames](../app/src/main/java/dev/androidfly/live/AppFrames.kt) checks the window before and after capture, crops, masks and compresses a frame. [VisualProtocol](../engine/src/main/kotlin/dev/androidfly/engine/live/VisualProtocol.kt) enumerates only the choices offered for that image, with redacted accessibility hints. It asks the provider for a single decision. The goal stays in the user's words. There is no local script for navigating the tabs.
4. [LivePolicy](../engine/src/main/kotlin/dev/androidfly/engine/live/LivePolicy.kt) checks the proposal locally. [AndroidDriver](../app/src/main/java/dev/androidfly/driver/AndroidDriver.kt) resolves named controls, or checks image-relative gesture coordinates against the current window, system insets and obstacles. The model cannot grant itself approval.
5. AndroidFly captures again before dispatch and verifies the result before requesting the next step. Model-selected tabs can remain valid when clocks elsewhere on screen change, provided the same tab strip, active page, fields and target remain in place. A moved control causes replanning. An unverified input is never blindly repeated. A new spoken goal invalidates the previous pending step.

## Choosing a step

Each request contains the current goal, previous goal or clarification if relevant, recent verified steps, a bounded JPEG and a map of available choices. Each eligible control receives an observation-specific action such as `tap_e17`. The provider can instead finish, ask a question, wait, hand off or control the session. The forced tool's enum and the local lookup table come from the same menu. An invalid answer is retried once. A late answer cannot authorize a different screen.

This follows the [TypeSafe Choice pattern](https://docs.typesafe.ai/primitives/choice) using the chosen WebRTC service. It does not send a second request to Jev or use invented confidence scores. [Freefall’s live agent](https://github.com/walidboulanouar/freefall/blob/main/src/freefall/live/agent.py) is a reference for interrupting tool work and avoiding duplicate clicks. Capture and input use Android APIs.

See the [provider contract](PROVIDERS.md#live-control-contract), [original design and platform references](LIVE-PLAN.md) and [Xiaomi and emulator results](TESTING.md#live-verification).
