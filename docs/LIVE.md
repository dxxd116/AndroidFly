# Live control

Tell Live what you want to do. Your Realtime model picks a suitable app from the names available on the phone. AndroidFly opens it, verifies the window and shares the screen for the next decision. You can switch apps, interrupt a pending action, answer a question or change the goal without returning to the editor.

## Try it in Clock

1. Enable **AndroidFly** in Android accessibility settings. Check that the home page says **Ready**. Live requires Android 10 or newer.
2. Open **Live control**. Select [OpenAI Realtime or Custom WebRTC](PROVIDERS.md). OpenAI accepts a [saved personal key](PROVIDERS.md#save-a-personal-api-key) or a [paired Mac](OPENAI-USB.md). Review the displayed destination. Use a test phone or apps with no private information.
3. Leave **Starting instruction** empty to speak, or enter the goal now. **Speak responses** controls spoken replies. The microphone stays available for interruptions even if this switch is off.
4. Tap **Start Live** to authorize the session, then grant the requested permissions. If you left the instruction blank, wait for **Listening**. Try “先打开世界时钟，再看秒表。” or “Show me times in other cities, then switch to the page for measuring elapsed time.” Wait for both changes and the result. Selecting a tab should leave timing stopped.
5. Try another sequence. During planning or a step preview, say “等一下” or “pause”. Wait for **Paused by voice**, then say “改为选择世界时钟” or “select World Clock instead”. Say “继续” or “resume” to return to an unfinished goal. To end the call, tap the red **Stop** button, use the foreground notification, or say “Stop Live” or “结束实时控制”.

Those phrases are examples. Live asks the model to choose from the current screen. You can interrupt in your own words. **Actions suspended** means AndroidFly is holding the next input. **Live keeps listening between requests**, including after a completed task or an uncertain result. Tap **Pause** to mute and take over, or say “pause” to keep listening for your next instruction. End the call with **Stop** to avoid continued microphone streaming and possible charges.

A short “stop” or “停止” suspends action immediately. OpenAI Live checks the same audio item a second time before muting. If it sounds like a different word, Live waits for a new instruction with the microphone on. A confirmed short stop, a check that times out or a model-selected stop cancels the goal and mutes. Tap **Resume** to listen again without replaying the cancelled goal. Use the red **Stop** for immediate shutdown regardless of recognition.

The regular command box remains available for reviewed tasks. It lets you inspect the transcript, edit it and press **Run** before any proposed app action. Prefer that mode when the recognition of a particular word matters.

## How Live chooses an app

A blank start waits for speech without sharing the screen. If no app is selected, the first request sends the eligible app names and temporary IDs to the configured provider. The model can infer an app from the task or ask a question. “Show my alarms” can open Clock.

Once an app is selected, each new instruction goes to the model with a fresh screenshot and the relevant accessibility tree of that app. For example, if you say “打开第三个对话”, the model sees the open app and decides what the third conversation refers to. AndroidFly has no local rule for finding or counting those rows. Only a model request to change apps or a manual selection opens the app directory again.

AndroidFly builds the list from launchable apps when Live starts. It excludes AndroidFly, protected system packages and unusable labels. Package identifiers stay in a local lookup table. A returned ID must belong to this request. For duplicate display names, use **Apps** to pick the correct package. If the directory exceeds the message size limit, Live asks you to pick manually and can still work in that app. Start a new session to include newly installed apps.

## Review a WeChat message

1. Tap **Start Live**. Say “Send myself an afternoon greeting in WeChat” or “用微信给我自己发一条下午问候” when Live is listening.
2. The model decides where to navigate from the visible screen. If your identity is unclear, tell it the exact chat name or open your own chat and identify it. Check the actual recipient. File Transfer Assistant is a separate destination.
3. Live can compose wording for a greeting or use wording you dictate. It writes a draft only when it can identify a chat title and a message box. An unrelated existing draft blocks this step. A draft may remain in WeChat even if you decline or stop.
4. To change the wording, say “Replace that with ‘Hope you're having a lovely afternoon!’” or “把刚才的内容改成‘下午好，祝你今天开心！’”. You can interrupt while Live is checking the draft or when the review appears. Live replaces only a draft it can still verify in the same chat. It leaves manually changed text alone.
5. Wait for **Send this message?** and check the displayed recipient and the entire revised draft. Say “Yes, send it” or “确认发送” to approve. Say “Don’t send” or “不要发送” to decline. A bare “yes” cannot send. Every edit requires a new review. You can tap **Stop** at any point.

The one-minute review applies only to that message in that chat. The phone checks the chat, draft and Send control again before acting. A cleared composer in the same chat indicates submission. Check the conversation for delivery. If Live cannot tell whether the send took effect, it leaves the result for you to check and never automatically retries.

For an unidentified navigation tap, the bar may offer **Say yes or no, or tap Allow**. Approval covers that tap alone. Other changes may still require a touch. These prompts come from the phone. A question asking which chat you mean comes from the provider.

WeChat screens can contain personal details including your profile and chat history. The provider receives the selected screen and microphone audio while Live is working. AndroidFly keeps the pending draft in memory for the task. For a follow-up about the draft, it can give the same provider its earlier proposed wording to revise. Its diagnostic events omit names, conversation text and spoken replies.

### If WeChat hides its controls

Some versions of WeChat provide an empty accessibility tree, even in an open conversation. The provider still receives the current screenshot and can choose a visible point. AndroidFly does not manufacture accessibility entries from pixels. For a message test, start with the intended conversation open and the message field empty. Keep the regular phone keyboard available.

On Android 14 and later, AndroidFly can verify text in a focused field through Android’s [accessibility input connection](https://developer.android.com/reference/android/accessibilityservice/InputMethod.AccessibilityInputConnection). It masks the field in the outgoing image. When Android omits the field from the tree, [on-device text recognition](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) checks the visible title and nearby label for message review. The model selects the field. After readback, a new screen decision can request voice review for a uniquely verified Send label. The model never needs to guess a pixel inside the label. Check the recipient and text on the review. The phone checks the same label, conversation and exact draft again before acting on an approval.

If a proposed step is blocked or the provider cannot finish a turn before dispatch, you can ask Live to edit or review the verified draft in the same call. No previous approval carries over. A changed chat, a manual edit, switching apps or stopping Live breaks the association. If text remains in the field after a call, review it yourself before beginning a new draft. AndroidFly does not adopt existing text from an earlier call.

## Switch apps

You can change the selected app without reconnecting. The new app’s visible content can be shared with the provider, including messages in a chat app. Switch only when you want that app included.

- **By voice**, describe what to do next or name the destination. Try “Open WeChat”, “切换到微信” or “Switch to Clock and show the stopwatch.” A single request can also span apps. For example, “Show my alarms, then open the calculator.” The provider can ask for a fresh app choice after a screen step.
- **By hand**, tap **Apps** in the Live bar, even before the first request, search by app name or package, and tap the desired entry. The microphone is muted while the picker is open. Selecting an app clears the old task and resumes listening for a fresh request once that app appears. **Cancel** leaves Live paused.

AndroidFly checks the selected package on the phone display before resuming the microphone or sharing the next image. When an unrelated app comes to the front, Live waits. To work in that app, select it with **Apps**. If a name is ambiguous, use the picker to check the package.

## Resume a paused call

Tap the triangular **Resume** button on the floating bar or **Resume** on AndroidFly’s home screen. If no app has been chosen, Resume returns to listening or resumes a pending choice. Otherwise the paused message names the selected app. If it’s already visible, Live continues there. Otherwise AndroidFly brings that app back to the phone screen and waits for its window. The microphone stays off during the return. If the app cannot open or its window does not appear within 20 seconds, Live stays paused. Tap **Resume** to retry or **Apps** to choose another app.

Resume keeps the same call and continues unfinished work. If Android already accepted an action, Live checks the result before deciding what to do next. If Live was waiting for an answer, the question reappears. A cancelled task stays cancelled.

## Move the Live bar

Drag the title or the plane icon to move the bar. Live remembers your position when a review opens and after you tap **Allow**. If the bar covers a proposed tap or swipe, it moves above or below the target when there is room. It returns to your preferred position after the step. On a short screen the expanded review may move up so its buttons stay visible.

If a window covers a proposed image tap, Live waits briefly. If the point stays covered, Live drops the tap and gives the model the current image, tree and original request. Moving the window later cannot trigger the old tap. A different tap gets its own review. You can move the bar, change the request or tap **Stop**.

## Control and privacy

- Keep the selected app full-screen on the phone. If another display takes input focus, Live can keep working in the one verified phone app. It checks only window metadata on other displays and directs gestures to display 0.
- **Check app access** opens a local picker. The 20-second check verifies the selected app’s window and reports whether Android exposes controls. It uses no microphone, screenshots or provider call.
- On Android 14 and later a docked keyboard can stay visible. AndroidFly hides keyboard, Chrome's native autofill toolbar and editable-field pixels, and excludes obscured controls from the model's choices. A password shortcut on that toolbar can appear on an ordinary page. AndroidFly identifies the toolbar by its native hierarchy and position, never by page text. Opening or dismissing the keyboard does not end Live. Typing and global navigation can wait for focus. Touch the selected app if Live requests it. On older Android versions, hide the keyboard before a projected image is captured.
- A transient obstruction suspends screen sharing and actions until AndroidFly can verify the app. The microphone mutes immediately for a different foreground app or a suspected private prompt, and after four seconds of continuously ambiguous window state. It resumes when the selected app returns, unless you paused it. A fully received instruction can finish transcribing during that wait. A partial recording cut off by a mute needs repeating. AndroidFly rechecks a pending action and verifies an already dispatched action without repeating it. See the [Chrome test](TESTING.md#chrome-with-a-second-display).
- Live keeps one WebRTC connection open. During listening it streams microphone audio to the selected destination. The provider also receives instructions, available app names and, once an app is selected, on-demand JPEG images, control hints and recent step descriptions. Each app choice can use additional credits. Provider charges and data policies apply. No continuous video feed is sent.
- Android 14 and later use accessibility window screenshots. Android 10–13 require Android screen sharing consent. On those versions the app crops the projection to the active window and masks known overlays. A transient overlay Android does not report can still appear. Avoid showing private material.
- AndroidFly masks known editable fields, checks the foreground app and blocks recognized credential screens. Pictures can still include personal content outside tagged controls. The app keeps session frames, conversation and temporary credentials in memory. The Mac helper only handles call setup. Ending the helper prevents new calls but does not terminate existing WebRTC media.
- Tapping a field while waiting for the first instruction is fine. A manual touch during an active operation can pause Live. Android can finish an input it already accepted. Stop cannot undo a completed action.
- Normal navigation can run automatically. Changes such as sending, deleting, adding items and overwriting fields, and taps with unclear labels can require review or handoff. Payment and password screens should be handled directly. Safety checks are heuristic.
- If Android accepts an input and the effect is delayed, Live checks again locally. It allows approximately six seconds of observation for ordinary controls and twenty for a website, plus the time required to capture usable frames. A slow result can continue the same task. If an image tap has no visible effect, the model receives the original task, updated screen and failed point. Live blocks a repeat and permits at most three missed or covered points before it asks for help with another tap. It never retries a send automatically.
- Rejected actions, unavailable choices, expired approvals, repeated tab proposals, a handoff, a response timeout and a request reaching 16 steps return to listening. There is no idle or session-wide step timer. Approvals still expire after a minute. Live can end when a selected app is persistently unresponsive, a protected screen is detected, the phone locks, or the provider, permission or service becomes unavailable.

### Opening a website in Chrome

Say “Open google.com in Chrome.” The model can choose to visit a single hostname supplied in the current instruction. AndroidFly opens the HTTPS home page with an Android intent directed to Chrome on the phone display. This works without tapping a text field, submitting through the keyboard, or obtaining focus from another display. The model cannot supply a replacement address. If a second instruction asks for the same destination while it is still loading, AndroidFly checks the first navigation before opening another tab. The same model request includes ordinary screen controls, so a site mention can also lead to a different action.

This shortcut supports plain domain names, including a spoken “dot”, and HTTPS addresses with no path beyond `/`. It does not extract a host from an email, a page, a query or an address containing a password. For other requests, Live can still use the on-screen controls. Verification requires Chrome's native address bar outside web content, an unfocused address field, the requested host or its `www` variant and a visible document. Chrome's loading indicator and recognized error codes prevent confirmation. A different redirect or a hidden address bar can leave navigation unverified. Page contents are still checked by the provider.

## Speech and screen threads

[LiveMediaThreads](../app/src/main/java/dev/androidfly/live/LiveMediaThreads.kt) starts two workers for one call. **FlySpeech** owns the WebRTC peer, speech events, transcription, interruption and playback controls. WebRTC runs its own native audio capture and playback. **FlyVideo** processes screenshot buffers, projection frames, masking, JPEG compression and the visual request payload. The screen stream consists of individual observations as needed. Both workers are released when Live ends.

Android's main thread owns window checks, task state, approvals and input. When new speech begins, the speech worker retires the older response immediately. A frame that finishes encoding after cancellation cannot send its old request. The app delivers speech events to the runner in order and rechecks the selected app before acting.

## How a turn works

1. [LiveForegroundService](../app/src/main/java/dev/androidfly/live/LiveForegroundService.kt) starts a visible session and dismisses the composer without inspecting the app beneath it. It owns the microphone, capture and notification lifetime.
2. [LiveRealtime](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRealtime.kt) handles audio turns and requests. A local sound briefly holds input while the provider checks for speech. A matching committed audio item supplies the transcript. For OpenAI, each step of a spoken goal includes that item's reference alongside the current choices and image. This lets the model resolve similar-sounding labels as new buttons appear. A redirect replaces the reference. Typed requests use text only for the goal.
3. [LiveAppProtocol](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveAppProtocol.kt) builds a separate, image-free app choice. The provider can keep the current app, select one listed ID or ask a question. The phone verifies a newly opened window before any screen request. The first app launch sets the starting point. A later switch counts as a verified step.
4. [LiveRunner](../engine/src/main/kotlin/dev/androidfly/engine/live/LiveRunner.kt) reads the current screen. [AppFrames](../app/src/main/java/dev/androidfly/live/AppFrames.kt) checks the window before and after capture, crops, masks and compresses a frame. [VisualProtocol](../engine/src/main/kotlin/dev/androidfly/engine/live/VisualProtocol.kt) enumerates only the choices offered for that image, with a filtered accessibility tree from the same window. It asks the provider for a single decision. The goal stays in the user's words. There is no local script for navigating the tabs.
5. [LivePolicy](../engine/src/main/kotlin/dev/androidfly/engine/live/LivePolicy.kt) checks the proposal locally. [AndroidDriver](../app/src/main/java/dev/androidfly/driver/AndroidDriver.kt) resolves named controls, or checks image-relative gesture coordinates against the current window, system insets and obstacles. The model cannot grant itself approval.
6. AndroidFly captures again before dispatch and verifies the result before requesting the next step. Model-selected tabs can remain valid when clocks elsewhere on screen change, provided the same tab strip, active page, fields and target remain in place. A moved control causes replanning. An unverified input is never blindly repeated. A new spoken goal invalidates the previous pending step.

## Choosing a step

Each screen request contains the current goal, previous goal or clarification if relevant, recent verified steps, a bounded JPEG, a filtered tree with control IDs, widget types, labels, state and positions, and a map of available choices. Each eligible control receives an observation-specific action such as `tap_e17`. The provider can finish, ask a question, wait or hand off. Session controls are offered only on the first decision for new speech. The forced tool's enum and the local lookup table come from the same menu. An invalid answer is retried once. A late answer cannot authorize a different screen.

This follows the [TypeSafe Choice pattern](https://docs.typesafe.ai/primitives/choice) using the chosen WebRTC service. It does not send a second request to Jev or use invented confidence scores. [Freefall’s live agent](https://github.com/walidboulanouar/freefall/blob/main/src/freefall/live/agent.py) is a reference for interrupting tool work and avoiding duplicate clicks. Capture and input use Android APIs.

See the [provider contract](PROVIDERS.md#live-control-contract), [original design and platform references](LIVE-PLAN.md) and [Xiaomi and emulator results](TESTING.md#live-verification).
