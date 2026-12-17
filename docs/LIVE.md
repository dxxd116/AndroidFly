# Live control

Live lets you speak while AndroidFly works in one app. It uses the selected Realtime provider to interpret the request and see the result of each step. You can interrupt a pending action, answer a question or change the goal without returning to the editor.

## Try it in Clock

1. Enable **AndroidFly** in Android accessibility settings. Check that the home page says **Ready**. Live requires Android 10 or newer.
2. Open **Live control**. Select [OpenAI Realtime or Custom WebRTC](PROVIDERS.md). OpenAI accepts a [saved personal key](PROVIDERS.md#save-a-personal-api-key) or a [paired Mac](OPENAI-USB.md). Review the displayed destination and choose **Clock**. Use a test app with no private information.
3. Leave **Starting instruction** empty to speak, or enter the goal now. **Speak responses** controls spoken replies. The microphone stays available for interruptions even if this switch is off.
4. Tap **Start Live** to authorize the session, then grant the requested permissions. Wait for **Listening**. From Stopwatch, try “先到计时，再回到闹钟。” or “Show me times in other cities, then switch to the page for measuring elapsed time.” Wait for both changes and the result. Selecting a tab should leave timing stopped.
5. Try another sequence. During planning or a step preview, say “等一下” or “pause”. Wait for **Paused by voice**, then say “改为选择世界时钟” or “select World Clock instead”. Say “继续” or “resume” to return to an unfinished goal. To end the call, tap the red **Stop** button, use the foreground notification, or say “Stop Live” or “结束实时控制”.

Those phrases are examples. Live asks the model to choose from the current screen. You can interrupt in your own words. **Actions suspended** means AndroidFly is holding the next input. Tap **Pause** to mute and take over, or say “pause” to keep listening for your next instruction.

A short “stop” or “停止” suspends action immediately. OpenAI Live checks the same audio item a second time before muting. If it sounds like a different word, Live waits for a new instruction with the microphone on. A confirmed short stop, a check that times out or a model-selected stop cancels the goal and mutes. Tap **Resume** to listen again without replaying the cancelled goal. Use the red **Stop** for immediate shutdown regardless of recognition.

The regular command box remains available for reviewed tasks. It lets you inspect the transcript, edit it and press **Run** before any proposed app action. Prefer that mode when the recognition of a particular word matters.

## Control and privacy

- Keep the selected app full-screen on the phone. If another display takes input focus, Live can keep working in the one verified phone app. It checks only window metadata on other displays and directs gestures to display 0.
- **Check app access** opens the chosen app and checks its window for 20 seconds. It uses no microphone, images or provider calls. Tap a harmless field in Chrome to check for **Ready · Keyboard and toolbar masked**.
- On Android 14 and later a docked keyboard can stay visible. AndroidFly hides keyboard, Chrome's native autofill toolbar and editable-field pixels, and excludes obscured controls from the model's choices. A password shortcut on that toolbar can appear on an ordinary page. AndroidFly identifies the toolbar by its native hierarchy and position, never by page text. Opening or dismissing the keyboard does not end Live. Typing and global navigation can wait for focus. Touch the selected app if Live requests it. On older Android versions, hide the keyboard before a projected image is captured.
- A transient obstruction suspends screen sharing and actions until AndroidFly can verify the app. The microphone mutes immediately for a different foreground app or a suspected private prompt, and after four seconds of continuously ambiguous window state. It resumes when the selected app returns, unless you paused it. A fully received instruction can finish transcribing during that wait. A partial recording cut off by a mute needs repeating. AndroidFly rechecks a pending action and verifies an already dispatched action without repeating it. See the [Chrome test](TESTING.md#chrome-with-a-second-display).
- Live keeps one WebRTC connection open. During listening it streams microphone audio to the selected destination. The starting instruction, app name, on-demand JPEG images, control hints and recent step descriptions may also be sent. Provider charges and data policies apply. No continuous video feed is sent.
- Android 14 and later use accessibility window screenshots. Android 10–13 require Android screen sharing consent. On those versions the app crops the projection to the active window and masks known overlays. A transient overlay Android does not report can still appear. Avoid showing private material.
- AndroidFly masks known editable fields, checks the foreground app and blocks recognized credential screens. Pictures can still include personal content outside tagged controls. The app keeps session frames, conversation and temporary credentials in memory. The Mac helper only handles call setup. Ending the helper prevents new calls but does not terminate existing WebRTC media.
- Tapping a field while waiting for the first instruction is fine. A manual touch during an active operation can pause Live. Android can finish an input it already accepted. Stop cannot undo a completed action.
- Normal navigation can run automatically. Changes such as sending, deleting, adding items and overwriting fields, and taps with unclear labels can require review or handoff. Payment and password screens should be handled directly. Safety checks are heuristic.
- If a direction would repeat an already verified tab in one goal, AndroidFly asks the model to reconsider and can stop to avoid looping. To visit that tab again, give a follow-up instruction.
- There is no five-minute limit on active work. A missing accessibility tree for the same verified window times out after 20 seconds. A protected screen, phone lock, provider change, lost permission or service disconnection can end Live. Idle listening initially lasts one minute and ends 25 seconds after a completed reply. A paused session also has a one-minute idle limit. Time spent muted behind a covering window is excluded. The app limits an instruction to 16 actions and a session to 32.

## Speech and screen threads

[LiveMediaThreads](../app/src/main/java/dev/androidfly/live/LiveMediaThreads.kt) starts two workers for one call. **FlySpeech** owns the WebRTC peer, speech events, transcription, interruption and playback controls. WebRTC runs its own native audio capture and playback. **FlyVideo** processes screenshot buffers, projection frames, masking, JPEG compression and the visual request payload. The screen stream consists of individual observations as needed. Both workers are released when Live ends.

Android's main thread owns window checks, task state, approvals and input. When new speech begins, the speech worker retires the older response immediately. A frame that finishes encoding after cancellation cannot send its old request. The app delivers speech events to the runner in order and rechecks the selected app before acting.

## How a turn works

1. [LiveForegroundService](../app/src/main/java/dev/androidfly/live/LiveForegroundService.kt) starts a visible session, opens the selected app and waits for the composer to leave. It owns the microphone, capture and notification lifetime.
2. [LiveRealtime](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRealtime.kt) handles audio turns and requests. A local sound briefly holds input while the provider checks for speech. A matching committed audio item supplies the transcript. For OpenAI, each step of a spoken goal includes that item's reference alongside the current choices and image. This lets the model resolve similar-sounding labels as new buttons appear. A redirect replaces the reference. Typed requests use text only for the goal.
3. [LiveRunner](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRunner.kt) reads the current screen. [AppFrames](../app/src/main/java/dev/androidfly/live/AppFrames.kt) checks the window before and after capture, crops, masks and compresses a frame. [VisualProtocol](../engine/src/main/kotlin/dev/androidfly/engine/live/VisualProtocol.kt) enumerates only the choices offered for that image, with redacted accessibility hints. It asks the provider for a single decision. The goal stays in the user's words. There is no local script for navigating the tabs.
4. [LivePolicy](../engine/src/main/kotlin/dev/androidfly/engine/live/LivePolicy.kt) checks the proposal locally. [AndroidDriver](../app/src/main/java/dev/androidfly/driver/AndroidDriver.kt) resolves named controls, or checks image-relative gesture coordinates against the current window, system insets and obstacles. The model cannot grant itself approval.
5. AndroidFly captures again before dispatch and verifies the result before requesting the next step. Model-selected tabs can remain valid when clocks elsewhere on screen change, provided the same tab strip, active page, fields and target remain in place. A moved control causes replanning. An unverified input is never blindly repeated. A new spoken goal invalidates the previous pending step.

## Choosing a step

Each request contains the current goal, previous goal or clarification if relevant, recent verified steps, a bounded JPEG and a map of available choices. Each eligible control receives an observation-specific action such as `tap_e17`. The provider can finish, ask a question, wait or hand off. Session controls are offered only on the first decision for new speech. The forced tool's enum and the local lookup table come from the same menu. An invalid answer is retried once. A late answer cannot authorize a different screen.

This follows the [TypeSafe Choice pattern](https://docs.typesafe.ai/primitives/choice) using the chosen WebRTC service. It does not send a second request to Jev or use invented confidence scores. [Freefall’s live agent](https://github.com/walidboulanouar/freefall/blob/main/src/freefall/live/agent.py) is a reference for interrupting tool work and avoiding duplicate clicks. Capture and input use Android APIs.

See the [provider contract](PROVIDERS.md#live-control-contract), [original design and platform references](LIVE-PLAN.md) and [Xiaomi and emulator results](TESTING.md#live-verification).
