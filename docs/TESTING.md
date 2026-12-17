# Verification guide

Use an isolated emulator with no personal information. The interactive demo reads its launcher and Clock. Native voice tests use a muted emulator and require an explicit flag. The repeatable emulator and host tests need no API key. The recorded [Xiaomi Live run](#live-verification) used an authorized OpenAI API session.

## Realtime provider upgrade

Use matching signing certificates and a disposable emulator. Run these checks with synthetic values and no external provider.

1. In 0.3.2 choose the temporary OpenAI option, enter a dummy value and activate the profile without testing. Install 0.3.3 over it. Launching the app should keep **Local** selected with no call in progress.
2. Tap **Local → OpenAI Realtime**. **API key** should open by default, with **USB Mac** as the only alternative. Check that **Custom WebRTC** still opens its own endpoint and authentication settings.
3. On a second upgrade path, start with an active saved key. The app should reopen with **OpenAI** selected. The API key page should display **Saved on this phone**, **Replace** and **Remove** without exposing the key. Remove synthetic test data before running the storage tests.

The first upgrade path passed on Android 17. The [provider settings tests](../app/src/androidTest/java/dev/androidfly/ProviderSettingsTest.kt) verify the available choices, security of the form and temporary credential cleanup. [Signaling tests](../engine/src/test/kotlin/dev/androidfly/engine/realtime/HttpsSignalingTest.kt) verify that old credentials and unconfigured profiles fail before any network or key lookup. A configured direct profile sends one multipart request to the OpenAI calls endpoint.

In [USB Mac offline check mode](OPENAI-USB.md), the Android 17 emulator paired with the Mac and sent an authenticated SDP offer. The helper reported **USB CHECK OK**. The emulator displayed the expected HTTP 503 from the local fixture. No OpenAI call was made.

The 0.3.3 build passed 131 engine tests, 45 Android unit tests in each of three variants, 26 Node.js tests and all 40 Android 17 emulator checks. The emulator run included the [Clock interruption test](#repeatable-emulator-checks). Both lint reports were clean. The nine provider and saved-key tests also passed separately after the test runner was updated to wait for the keyboard to close and the viewport to settle before checking button visibility.

The exact optimized ARM64 preview loaded native WebRTC audio and decoded three offline samples for opening Clock, tapping Stopwatch and opening Settings in Mandarin and English. The tests used recorded fixtures on a muted emulator.

### Xiaomi 0.3.3 verification

On 16 December 2026 the Xiaomi 12 Pro received an in-place update from 0.3.2 to **0.3.3** (version code 15). Its installed APK matched `AndroidFly-0.3.3-arm64.apk` with SHA-256 `83f2e73df6b307439c2a0469b40d348083fd770873ee9d1c76374d1ccd5a2779`. The certificate matched the previous build. APK signature verification, 16 KiB ZIP alignment and the microphone and accessibility permission checks passed.

The phone reopened with **OpenAI** selected. The provider page showed only **API key** and **USB Mac** for OpenAI, plus the separate **Custom WebRTC** profile. **API key** was selected with **Replace** and **Remove** available. The secure window flag was active. The check did not read the key or start a paid session.

### Earlier 0.3.2 upgrade

Updating 0.3.1 on Android 17 removed the old server URL and preserved the encrypted test record byte for byte. Selecting **API key** again and restarting restored the profile.

On 16 December 2026 the signed **0.3.2** ARM64 preview (version code 14) was installed over 0.3.1 on the Xiaomi 12 Pro. The installed package matched `AndroidFly-0.3.2-arm64.apk` with SHA-256 `2b94eb80d62704dc4a2a1b885f23bf044c7509c54f62a737e559154bc7b2f79b`. The old and new signing certificates matched. APK signature verification and 16 KiB ZIP alignment passed. Microphone permission and AndroidFly accessibility remained enabled.

The updated phone opened with **OpenAI** selected. **API key** was selected and showed **Replace** and **Remove** with the secure window flag set. No key was entered, displayed or copied and no OpenAI session was started for this upgrade check.

## Saved OpenAI API key

Use a disposable emulator and synthetic values. The procedure below never requires a real API key. Install the debug and test APKs using the [emulator setup](#automated-android-tests).

```sh
./gradlew :engine:test --tests '*OpenAiApiKeyTest'
adb -s "$SERIAL" shell am instrument -w -r \
  -e class dev.androidfly.OpenAiKeyStoreTest,dev.androidfly.SavedKeySettingsTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

- [Signaling tests](../engine/src/test/kotlin/dev/androidfly/engine/realtime/OpenAiApiKeyTest.kt) verify the HTTP destination, bearer header, selected model, multipart SDP, denial messages, disabled redirects and isolation from all other connection paths. They use an in-memory HTTP fixture.
- [Storage tests](../app/src/androidTest/java/dev/androidfly/OpenAiKeyStoreTest.kt) use Android Keystore and a separate random test namespace. They cover encryption, replacement failure, corrupted data, a lost wrapping key, concurrency and removal.
- [Settings tests](../app/src/androidTest/java/dev/androidfly/SavedKeySettingsTest.kt) exercise the real field, cancellation, replacement, deletion and provider switching. They skip a device with a pre-existing personal key. The secure window flag is active while the API key tab is open. Both editable text and input text in the accessibility tree must be masked.

The 0.3.1 verification run passed 132 engine tests, 45 Android unit tests per build variant, 26 broker tests and 40 Android 17 emulator tests. The emulator total includes the [Clock check and provider suite](#repeatable-emulator-checks) and the nine storage and settings tests above. Both debug and release lint were clean. In earlier checks an error message and a test action could move out of view as the keyboard opened. The settings page now brings errors into view and the test waits for the action to be visible. The full rerun passed without skipped tests.

A manual check on a muted Android 17 emulator saved a synthetic project key, relaunched the app in a new process and confirmed **OpenAI** was selected. Selecting **Local** and relaunching kept the app local. Selecting **OpenAI Realtime** again reused the profile and displayed **Replace** and **Remove**. The saved value was absent from both preferences and the encrypted record when searched as plain text. Removal deleted the record. No provider call was made with a synthetic key.

### Xiaomi 12 Pro on Android 15

On 16 December 2026 the signed **0.3.1** preview (version code 13) was installed over 0.3.0. The installed APK and preview both had SHA-256 `e0e8b87998a1f3603e8ca3d829189037d2a0a365fc396e0b0e23c334610b2156`. Signature and 16 KiB ZIP alignment checks passed. The certificate was unchanged and microphone and accessibility grants were preserved.

The API key tab was verified on the phone with the secure window flag set. Device automation was stopped before entry. The owner privately entered the key and reported **WebRTC test passed** followed by saving the key. This confirms direct call setup. Cold-process persistence was checked independently on the emulator with synthetic data. No real API key or key-entry screenshot was collected.

For a real connection follow the [personal key guide](PROVIDERS.md#save-a-personal-api-key). Stop device automation before entering real credentials. Check for **WebRTC test passed** directly on the phone. A connection test can incur charges.

## Live verification

### Chrome with a second display

Use a USB-connected test phone that already has an active app on a virtual display. Record the virtual display ID and swipe count without stopping that app. In a terminal on the host, run `node tools/chrome-live-fixture.mjs 8765`. In a separate terminal, check `adb -s "$SERIAL" reverse --list` and use `adb -s "$SERIAL" reverse --no-rebind tcp:8765 tcp:8765` if the port is available. Use a different free port in both commands if needed.

1. Open `http://127.0.0.1:8765/` in a new Chrome tab on the phone. Verify **Choose a place** and the server's **Page opened** event. This page needs no account. Only predefined test events are logged.
2. Select **Live control → Chrome**, leave the instruction blank and check the provider. With permission to use the microphone, share Chrome and incur provider charges, tap **Start Live**. Wait for **Listening** and one virtual swipe.
3. Ask Live to pick Orchard and then Lemon. The fruit buttons appear only after the place selection. Verify both events in order and **Result shown**. Stop Live and check that microphone capture ended.
4. Compare the host timestamps (UTC) with the phone's AndroidFlyLive and LiteSwipeVirtual logs (phone local time). Look for **phone target verified**, the actual focus flags, the two verified steps and further swipes on the same virtual display. A successful WebRTC connection alone does not verify the actions.
5. Stop the local server with Ctrl+C and remove only the mapping created for the test with `adb -s "$SERIAL" reverse --remove tcp:8765`.

#### Keyboard and interference checks

Use the same setup with `http://127.0.0.1:8765/keyboard`. For a local check, select Chrome, tap **Check app access**, then tap **Test field**. No text is needed. Look for **Ready · Keyboard and toolbar masked**. The 20-second check must finish without a provider call, microphone, image or app input from AndroidFly.

For the voice run, reload the local test page and leave the starting instruction blank. Wait for **Listening** before tapping **Test field**. Give one natural instruction to select Harbor followed by Pear. Avoid touching the screen while the request runs. Check whether Android keeps the keyboard visible at each action. If the other display dismisses it, leave the session running and verify the next step. Count any clarifications separately from single-utterance successes. Confirm the page result independently of the bar, then tap the red **Stop**.

Check for `focused=false, active=false, externalFocus=true, keyboard=true` in AndroidFlyLive and confirm the same phone app, keyboard and focused virtual app in Android's accessibility window metadata. The page records predefined focus, viewport and selection events. A viewport resize alone cannot establish that the keyboard was open. Compare the two page selections with Live's verified step count and check that LiteSwipe keeps the same display and advances its swipe count.

The [window selector tests](../app/src/test/java/dev/androidfly/driver/LiveWindowPolicyTest.kt) cover Xiaomi's scaled bars, microphone indicator, passive docked keyboard and rejected overlays. The [Chrome toolbar tests](../app/src/test/java/dev/androidfly/driver/ChromeKeyboardAccessoryTest.kt) cover the native autofill strip. The [gesture tests](../app/src/test/java/dev/androidfly/driver/LiveGeometryTest.kt) check focus and obstruction boundaries. [LiveRunner tests](../engine/src/test/kotlin/dev/androidfly/engine/live/LiveRunnerTest.kt) cover interruption before dispatch and while verifying a result, voice redirects and committed speech during a window change. The [frame tests](../app/src/androidTest/java/dev/androidfly/live/AppFramesTest.kt) decode an in-memory JPEG to check that keyboard and field pixels are black.

#### Two-display keyboard regression on an emulator

[LiveKeyboardTest](../app/src/androidTest/java/dev/androidfly/LiveKeyboardTest.kt) uses a real keyboard, Android accessibility actions, window capture, the Live service and a local WebRTC peer. Speech events and the model's choices come from the test. The test reads the offered controls and asks for **Harbor**, then **Pear**, then verifies the result in the browser. It never connects to OpenAI.

Use a disposable, muted API 34+ emulator with AndroidFly debug and its instrumentation APK installed. Follow the same microphone and accessibility setup as [Live Clock](#repeatable-emulator-checks). Enable the on-screen keyboard if the emulator has a hardware keyboard. Start `node tools/chrome-live-fixture.mjs 8766` locally and forward that port with `adb -s "$SERIAL" reverse --no-rebind tcp:8766 tcp:8766`. Use the test browser below, or stage `http://127.0.0.1:8766/keyboard` in an already configured emulator Chrome and pass `-e liveKeyboard com.android.chrome`.

The two [test apps](../tools/keyboard-fixtures) are independent of the shipping APK. Build them with a JDK 17+ and Android Build Tools 36.0.0. Set `ANDROID_JAR` to the installed platform's `android.jar` if the SDK does not have the `android-36` directory. Use a fresh emulator without an existing secondary display.

```sh
bash tools/keyboard-fixtures/build.sh
agent-device install build/keyboard-fixtures/Browser.apk --platform android --serial "$SERIAL"
agent-device install build/keyboard-fixtures/Secondary.apk --platform android --serial "$SERIAL"
adb -s "$SERIAL" emu multidisplay add 1 720 1280 240 0
adb -s "$SERIAL" shell dumpsys activity activities | grep 'Display #'
```

Set `SECONDARY` to the new Android display ID. It can differ from the emulator slot number. Start the secondary activity first, then bring the browser to display 0 before starting instrumentation. Connect AndroidFly accessibility within 25 seconds of MainActivity opening. Keep other UI automation services disconnected.

```sh
adb -s "$SERIAL" shell am start --display "$SECONDARY" -W -n dev.androidfly.focusfixture/.Secondary
adb -s "$SERIAL" shell am start --display 0 -W -n dev.androidfly.keyboardfixture/.Browser
adb -s "$SERIAL" shell am instrument -w -r \
  -e liveKeyboard dev.androidfly.keyboardfixture -e testMutedMicrophone true \
  -e class dev.androidfly.LiveKeyboardTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

Tap the **Emulator second screen** button once when the keyboard appears. Check `adb -s "$SERIAL" logcat -s AndroidFlyLive:I LiveKeyboardTest:I FlyFocus:I` for the other display's pulse, the four focus and keyboard flags above, and `[(0, true), (1, true), (2, true)]`. The strict check requires the keyboard at each decision and at the result. Compare the two verified actions with the page events. A second stress run can add `-e allowKeyboardDismissal true` and several taps on the other display while Live is acting. In this mode the keyboard must start open, and the test records subsequent visibility changes while checking both choices. A repeated observation is allowed. Duplicate selections are not.

Restore the emulator accessibility and keyboard settings. Remove emulator slot 1 with `adb -s "$SERIAL" emu multidisplay del 1`, remove the test's port mapping with `adb -s "$SERIAL" reverse --remove tcp:8766`, and stop the fixture server. Discard the disposable emulator or uninstall the two test apps.

#### Separate speech and video workers

Run [LiveMediaThreadsTest](../app/src/androidTest/java/dev/androidfly/live/LiveMediaThreadsTest.kt) on the muted emulator. It holds the video thread behind a latch. The speech thread must still deliver speech onset, handle an interruption and transcribe a new turn. Both workers must exit and the peer must close even when the owner scope is cancelled. The [transport tests](../engine/src/test/kotlin/dev/androidfly/engine/live/LiveRealtimeTest.kt) hold a visual request in a queue and reject the old image after speech starts.

With the local keyboard fixture still running, repeat the keyboard instrumentation command above using `-e class dev.androidfly.live.AppFramesTest#slowVideoCaptureDoesNotBlockMainAndACancelledCaptureCanRecover`. This checks a delayed screenshot callback, cancellation and a new capture on the real window. The [native peer tests](../app/src/androidTest/java/dev/androidfly/rtc/LivePeerTest.kt) use the explicit speech looper and the default main looper. During Live, `adb -s "$SERIAL" shell 'ps -T -p $(pidof dev.androidfly) | grep -E "FlySpeech|FlyVideo"'` should show different thread IDs. Verify that both disappear after Stop.

#### AndroidFly 0.3.10 results

On 17 December 2026 the Xiaomi 12 Pro received **0.3.10** (22) in place. Its APK matched the signed ARM64 preview. LiteSwipe continued running on display 240. AndroidFly retained accessibility and microphone permission. Installing the update did not turn on the microphone.

During the 10:35–10:38 OpenAI call on the Xiaomi, Android reported `FlySpeech` (14810) and `FlyVideo` (14811) in process 32460. The WebRTC answer arrived on 14810. Speech started with Chrome’s keyboard open and the native accessory masked. LiteSwipe made six swipe attempts on display 240. The keyboard closed as focus shifted. After several voice turns the page recorded **Harbor** once and Live verified the tap. A 3.36-second gap in window identification included a speech event. Later, Chrome left the foreground for about 20 seconds. Live muted and resumed in the same call when Chrome returned.

The user changed the request and tapped Stop. The page never recorded Pear in that call, so this run leaves single-command completion of both steps unverified. A second call entered review twice and ended with zero verified actions. After each call both worker threads had exited, the Live service was gone and AndroidFly’s microphone was off. The local preview bundle includes the device timeline in `dist/verification/README.md`.

On Android 17, the emulator showed distinct worker IDs for speech (10339) and video (10340) in the same AndroidFly process. The WebRTC answer arrived on the speech worker. The deliberate video stall, capture cancellation and native peer checks passed. The Clock test completed two steps, redirected before a pending tap, paused and resumed without replay, and ended by explicit voice event. The scripted browser test completed **Harbor → Pear** with the keyboard visible at both decisions and the result while a second app received a tap on display 3. With four secondary taps the keyboard disappeared and returned. Both selections still happened once. Three earlier runs completed the actions but failed the stricter visibility check. These tests use real Android input and local WebRTC with scripted decisions and speech events.

The host suite passed 181 engine tests, 80 Android unit tests for each of three variants and 27 Node.js tests. Both lint reports were clean. The emulator passed 45 general instrumentation tests plus the separate Clock, blocked capture and two keyboard scenarios. The exact signed preview passed a native WebRTC audio check and all three offline speech samples. The Android 10–13 projection path was compiled only.

#### Xiaomi Chrome voice tests on 17 December

On **0.3.6** and **0.3.7**, opening the keyboard could make an ordinary Chrome page look like a login form. Android exposed a saved-password shortcut among the app controls, and the default accessibility tree flattened its native toolbar. **0.3.8** restored the hierarchy for the selected Chrome window, excluded the native keyboard accessory and verified the mask with the local check.

At 09:51–09:54 Shanghai time on **0.3.8**, the local page recorded **Harbor → Pear** with clarifications. Live verified both actions. The keyboard was visible at the start and dismissed during the sequence. LiteSwipe made attempts 65–73 on display 239. After two further verified actions the call ended unexpectedly with a voice-stop status. The user had not addressed AndroidFly. The status could come from either the transcript shortcut or a model choice.

At 10:06–10:08 on **0.3.9**, LiteSwipe made attempts 13–17 on display 240. Chrome's keyboard and native toolbar were masked. The status bar showed a misheard instruction and diagnostics identified a short stop **transcript**. AndroidFly muted and allowed Resume in the same call. The page recorded only Harbor. A 2.3-second window disruption also caused a repeat request. The user confirmed they wanted Harbor followed by Pear and tapped Stop at the end. Version 0.3.10 uses the original speech reference during visual decisions, independently checks short stops and waits through brief window transitions.

#### AndroidFly 0.3.6 results

On 16 December 2026 the signed **0.3.6** preview (18) was installed over 0.3.5 on the Xiaomi 12 Pro. The installed binary matched the ARM64 preview. LiteSwipe kept running Kuaishou on display 238 through its duration limit at 20:37:29. The phone remained locked during that run, so no Chrome voice command ran on it. Replaying the window layout from the incident with the compiled selector confirmed that 0.3.6 accepts the same full-screen Chrome window with a passive docked keyboard, with or without AndroidFly's toolbar.

On Android 17 the local WebRTC test ran against the WebView fixture on display 0. A tap on display 4 left the browser both inactive and unfocused with its keyboard visible. At 20:28:13 Shanghai time AndroidFly reported exactly that state. The page recorded **Harbor → Pear** once each. The keyboard was visible at the initial decision, the second decision and the result. Two stress runs with four secondary taps each recorded **visible → hidden → visible** and completed both actions. A separate run with a keyboard change also completed both choices but failed the strict keyboard-visibility assertion. These are emulator results with scripted speech and decisions.

The host checks passed 146 engine tests, 62 Android unit tests per build variant, and 27 Node.js tests. Debug and release lint reported no issues. The signed preview passed the native WebRTC audio check and all three offline speech samples. The emulator passed the Clock interruption test and 40 other instrumentation tests.

#### Xiaomi 0.3.5 result

On 16 December 2026 the Xiaomi 12 Pro ran AndroidFly 0.3.5 (17) with OpenAI Realtime and Chrome on display 0. LiteSwipe kept Kuaishou running on display 238. AndroidFly confirmed Chrome in 1.33 seconds. During the call, Android reported Chrome as both inactive and unfocused while Kuaishou had focus. The same Live session verified two actions and the local page independently recorded **Orchard → Apple**, matching the user's confirmed selection. There were several spoken clarifications. This run demonstrated follow-up voice control. It did not establish that one utterance completed both steps.

LiteSwipe recorded attempts 176–183 during the session and 184 after it. AndroidFly ended with two verified steps. Android reported no active microphone capture or Live foreground service afterward. The local server and USB port mapping were removed.

For 0.3.5, 131 engine tests, 55 Android unit tests per variant, 26 Node.js tests and 40 Android 17 emulator tests passed. Debug and release lint reported no issues. The emulator's Clock test used a local model fixture for a two-step command and interruption. The signed ARM64 preview passed the native audio and three offline speech checks.

### Xiaomi 12 Pro with OpenAI Realtime

On 16 December 2026 the ARM64 preview **0.3.0** (version code 12) ran on Android 15. The installed APK and the signed preview both had SHA-256 `da7634e93d0ab8907d402fb7875fea6f6ff852f81b48f26e5b70622f22de3111`. The certificate matched 0.1.5. Signature verification and 16 KiB ZIP alignment passed.

For both calls, **时钟** was selected and the starting instruction was empty. The user tapped **Start Live**. The [USB Mac helper](OPENAI-USB.md) negotiated a call with OpenAI (`gpt-realtime-2.1`, HTTP 201). The user spoke Mandarin into the phone. No tap sequence was supplied by the test harness.

| Test | Observed on the phone |
| --- | --- |
| Multi-step navigation | One utterance moved from World Clock to Timer and back to World Clock. A follow-up selected Stopwatch. “先到计时，再回到闹钟。” then selected Timer and Alarms in order. No step approval was required. |
| Change during verification | Speech suspended the runner after Alarms became selected. The request to close the app replaced the previous request. Clock left the foreground and AndroidFly ended the session when the selected app became unavailable. |
| Interrupt and redirect | In the second call the sequence began with Stopwatch, with Timer next. “嗯 等一下” suspended work after the Stopwatch change. The next request redirected to Alarms before a separate **Paused by voice** state was observed. No Timer selection was observed in this sequence. A further instruction navigated back to Stopwatch. |
| Spoken stop | “嗯，可以了，停止” produced **Stopped by voice**. Android reported microphone capture ended, no Live foreground service and, after the helper exited, no USB port forwarding. |

The phone evidence consists of sampled screen states. The deterministic emulator test below separately checks interruption during a pending tap preview. No alarm edit or running timer was observed. The device run did not independently measure the quality of speaker playback, test a second commercial provider or exercise Android 10–13 screen projection.

### Repeatable emulator checks

Use the [offline speech build and fixtures](#reproduce-offline-speech) and the [debug installation steps](#automated-android-tests) on a disposable, muted ARM64 emulator with API 34 or newer. Use English Google Clock, dismiss any first-run tips and grant AndroidFly microphone access. Run the two commands separately. For the first, connect AndroidFly accessibility within 25 seconds of the test launching AndroidFly, then restore its original setting after the test. Do not attach a second UI automation service.

```sh
adb -s "$SERIAL" shell am instrument -w -r \
  -e liveClock true -e testMutedMicrophone true \
  -e class dev.androidfly.LiveClockTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner

adb -s "$SERIAL" shell am instrument -w -r \
  -e testMutedMicrophone true -e speech true \
  -e class dev.androidfly.rtc.AndroidRealtimePeerTest,dev.androidfly.rtc.SyntheticAudioTest,dev.androidfly.ProviderSettingsTest,dev.androidfly.voice.LocalVoiceTest,dev.androidfly.HeaderVersionTest,dev.androidfly.rtc.LivePeerTest,dev.androidfly.live.AppFramesTest,dev.androidfly.live.LiveMediaThreadsTest,dev.androidfly.LiveSetupTest,dev.androidfly.OpenAiKeyStoreTest,dev.androidfly.SavedKeySettingsTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

[LiveClockTest](../app/src/androidTest/java/dev/androidfly/LiveClockTest.kt) uses real Google Clock, Android window images, tap dispatch and an HTTPS/WebRTC loopback peer with scripted speech events and decisions. It checks two successive tab changes and verified step history. A new turn interrupts the next Timers preview. A monitor checks the selected tab during the redirect, and the test ends the session by voice event. Both commands passed twice on Android 17 (API 37). Each full run reported **1** Clock test and **30** additional tests, with zero ignored tests.

The same build passed **124** engine tests, **45** Android unit tests for each of debug, preview and release, and **26** Node broker tests. Debug and release lint reported no issues. Reproduce the full build after preparing the voice assets and samples.

```sh
./gradlew -PofflineVoice -PvoiceSamples check :app:assembleRelease :app:lintRelease \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:assemblePreview
node --test broker/*.test.mjs
```

## Build and host tests

Use JDK 17 or 21, Android SDK Platform 36, Build Tools 36.0.0 and Node.js 22 or later.

```sh
./gradlew :engine:test :app:testDebugUnitTest :app:lintDebug \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:assemblePreview
./gradlew check :app:assembleRelease :app:lintRelease
node --test broker/*.test.mjs
```

The engine tests cover local grammar, target resolution, cancellation, task review, private data, model output, provider validation, HTTPS signaling and the Realtime session. The Android unit tests cover screen extraction and speech lifecycle. The Node.js helper tests use a stub upstream.

## Automated Android tests

Start a fresh ARM64 or x86_64 emulator with `-no-audio`. Use a Google APIs image with Android 13 or later for the full test run. Select the serial printed by `adb devices`. The examples use [agent-device](https://github.com/callstack/agent-device) to install the APKs. You can also use Android Studio for installation.

```sh
export SERIAL=emulator-5554
agent-device install app/build/outputs/apk/debug/app-debug.apk --platform android --serial "$SERIAL"
agent-device install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk --platform android --serial "$SERIAL"
```

Open AndroidFly. Tap the microphone, read the notice and allow audio while using the app on this muted emulator. Cancel listening. Close any agent-device screen-inspection session before running the AndroidX runner. Android permits only one UI automation service on the emulator, and the USB pairing check uses it to simulate the authorized ADB shell.

```sh
adb -s "$SERIAL" shell am instrument -w -r \
  -e testMutedMicrophone true \
  -e class dev.androidfly.ProviderSettingsTest,dev.androidfly.rtc.AndroidRealtimePeerTest,dev.androidfly.rtc.SyntheticAudioTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

Omit `-e testMutedMicrophone true` to skip tests that open the capture device. The test HTTPS server listens on the emulator's loopback interface. It generates a per-run certificate and changes trust only inside the test process. Real native WebRTC peers exchange offers, answers, audio and data-channel events. The protocol fixture returns deterministic decisions and a canned draft. It does not call a commercial model. The synthetic audio check separately verifies that decoded audio contains a signal.

### Optional speech sample

The synthetic audio test normally generates a frequency sweep in memory. To check intelligibility, use a short, non-private synthetic phrase in a local file named `command.pcm`. Supply 16 kHz mono signed 16-bit little-endian PCM with some leading and trailing silence, at most five seconds total. Only use this option on a muted test emulator running the debuggable APK.

```sh
adb -s "$SERIAL" shell -T "run-as dev.androidfly sh -c 'cat > cache/test-command.pcm'" < command.pcm
adb -s "$SERIAL" shell am instrument -w -r \
  -e testMutedMicrophone true -e voiceFixture pcm \
  -e class dev.androidfly.rtc.SyntheticAudioTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell run-as dev.androidfly ls cache
```

The test replaces each capture buffer with the sample or silence. The receiving peer writes decoded audio into the debuggable app's cache only in this explicit fixture mode. The filename includes its sample rate. For a 48 kHz result, export it as follows.

```sh
adb -s "$SERIAL" exec-out run-as dev.androidfly cat cache/test-decoded-48000.pcm > decoded.pcm
ffmpeg -f s16le -ar 48000 -ac 1 -i decoded.pcm -ar 16000 decoded.wav
```

Listen to the result or transcribe it with a local speech recognizer. The production app has no file-input interface.

## Interactive test with Google Clock

Use an English test emulator with Google Clock. Select **Alarms** in Clock before starting, then go Home. This ensures **Stopwatch** can be selected and the test observes a real change. Instrumentation restarts the app process, so Android may need to reconnect the accessibility service.

```sh
adb -s "$SERIAL" shell am instrument -w -r \
  -e interactiveClock true -e class dev.androidfly.InteractiveClockTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

Within three minutes, complete these steps on the test emulator.

1. Wait for AndroidFly to open in **Custom** mode. If it shows **Set up**, open Android accessibility settings. Enable AndroidFly or toggle the existing service off and on, then reopen the app.
2. Type `Open Clock and tap Stopwatch` and tap **Run**. Choosing a built-in example switches to Local, so enter the words directly.
3. Check that the sharing prompts name the test host `127.0.0.1` and tap **Share** separately for the launcher and Clock.
4. Confirm the highlighted tab is **Stopwatch** and choose **Allow**. The test checks the package and selected tab, the two actions and the three decisions over one connection. It also verifies that switching to Local closes a paused session.

This test does not start the stopwatch or change an alarm. Check the runner's `OK` line and the individual test results. A process exit status alone does not prove a passing instrumentation suite.

## Optimized preview

The ARM64 preview uses R8 and a local debug signing key. Its separate native smoke test runs against the optimized app without adding AndroidX test dependencies to it.

```sh
./gradlew -PpreviewSmoke :app:assemblePreview :app:assemblePreviewAndroidTest
agent-device install app/build/outputs/apk/preview/app-preview.apk --platform android --serial "$SERIAL"
agent-device install app/build/outputs/apk/androidTest/preview/app-preview-androidTest.apk --platform android --serial "$SERIAL"
adb -s "$SERIAL" shell am instrument -w -r dev.androidfly.test/dev.androidfly.PreviewNativeTest
```

Look for `WebRTC native audio ready` and instrumentation code `-1`. Reopen AndroidFly and check **Ready** before manual tasks. If Android shows a disconnected service after instrumentation, reconnect it from accessibility settings.

## Reproduce offline speech

The optional build checks both the production native recognizer and the complete capture-to-parser path. The test APK alone receives synthetic PCM fixtures. For example, use these local macOS commands with FFmpeg to create 16 kHz mono recordings in an ignored directory.

```sh
python3 tools/prepare_voice.py
cache=.gradle/speech-cache
mkdir -p "$cache/samples"
say -v Tingting -r 154 -o "$cache/chinese.aiff" '打开时钟，然后点击秒表。'
say -v Samantha -r 146 -o "$cache/english.aiff" 'Open Clock and tap Stopwatch.'
say -v Tingting -r 146 -o "$cache/settings.aiff" '打开设置。'
for sample in chinese english settings; do
  ffmpeg -v error -y -i "$cache/$sample.aiff" \
    -af 'adelay=300:all=1,apad=pad_dur=0.5' -ar 16000 -ac 1 \
    -f s16le "$cache/samples/$sample.pcm"
done
./gradlew -PofflineVoice -PvoiceSamples :app:assembleDebug :app:assembleDebugAndroidTest
```

Install both debug APKs on the isolated muted emulator as above. The microphone grant is required for the WebRTC and real AudioRecord silence checks.

```sh
adb -s "$SERIAL" shell am instrument -w -r \
  -e testMutedMicrophone true -e speech true \
  -e class dev.androidfly.ProviderSettingsTest,dev.androidfly.rtc.AndroidRealtimePeerTest,dev.androidfly.rtc.SyntheticAudioTest,dev.androidfly.voice.LocalVoiceTest \
  dev.androidfly.test/androidx.test.runner.AndroidJUnitRunner
```

For the optimized checks, use the following commands on an ARM64 emulator.

```sh
./gradlew -PofflineVoice -PvoiceSamples -PpreviewSmoke :app:assemblePreview :app:assemblePreviewAndroidTest
agent-device install app/build/outputs/apk/preview/app-preview.apk --platform android --serial "$SERIAL"
agent-device install app/build/outputs/apk/androidTest/preview/app-preview-androidTest.apk --platform android --serial "$SERIAL"
adb -s "$SERIAL" shell am instrument -w -r -e speech true dev.androidfly.test/dev.androidfly.PreviewNativeTest
```

The preview test decodes the three phrases with automatic language selection, checks the words, prints timings and expects code `-1`. The debug tests exercise explicit Mandarin and English, the automatic language setting, editing controls, silence handling and unchanged transcripts passed into the parser. Voices on other systems can produce different words. Inspect the actual transcript if a phrase differs.

## Earlier 0.1.3 results on Android 17

The development test device was an ARM64 Google Play emulator running Android 17, API 37.

| Check | Observed result |
| --- | --- |
| JVM and broker suites | 66 engine tests, 30 Android unit tests and 26 broker tests passed. The same Android unit suite passed for debug, preview and release. Lint found no issues in debug or release. |
| Native and UI suite | All 15 automated emulator tests passed on a full 0.1.3 rerun. The new voice test verifies that the offer identifies the microphone track, recording stays off until requested, and media capture stops while the data channel remains available. They covered USB pairing with a simulated Realtime peer, provider switching, credential isolation and removal, HTTPS signaling, ordered events, voice draft review, audio decoding, local voice settings, real offline speech decoding through the command parser, silence and cancellation. |
| Spoken sample | A locally synthesized “Open Clock” crossed the WebRTC audio track. An offline Whisper model transcribed the receiving peer's decoded PCM as “Open Clock”. |
| Custom WebRTC control | The interactive Clock test passed. AndroidFly opened Google Clock using a decision from a local test endpoint. The selected tab changed from Alarms to Stopwatch after approval. Switching to Local also stopped a paused provider task and released its session. |
| Local control | AndroidFly searched Settings for battery and highlighted **Battery Saver reminders**. The command `打开设置，然后点击显示` opened **Display & touch**. A repeated request for the selected Stopwatch tab succeeded without tapping another control. Pause and Stop canceled a pending step in Settings. |
| Packaging | The ARM64 preview passed native startup, APK signature verification and 16 KiB ZIP alignment checks. The universal release APK was built unsigned. |

In an initial 0.1.3 run, a UI assertion did not find the standard-key rejection notice. The focused test and the full rerun both passed. A native connection timed out once during earlier development. Subsequent repeated runs and the final suite passed. Android Emulator's virtual microphone injector crashed its test instance, so the speech check supplied synthetic samples at the WebRTC capture callback and verified audio at the receiving peer.

The optimized 0.1.2 APK also paired over ADB reverse with the Mac helper in `--check` mode. The helper accepted the phone’s authenticated SDP, generated the intentional offline 503 result and removed the mapping on exit. The Mac direct-key exchange used a simulated upstream and mocked dialog. Both macOS dialog scripts compiled. That offline emulator run used no live provider account. The emulator's Android speech service lacked an English model. The 0.1.1 ARM64 preview decoded all three synthetic samples in approximately 1.9–2.6 seconds per utterance on the final optimized run. Real Mandarin dictation and both voice and text control passed on the [Xiaomi running Android 15](XIAOMI-VOICE.md).

For a reviewed-command acceptance check, configure the selected service using the [provider guide](PROVIDERS.md). Optionally run **Test connection** in a separate session, then speak a harmless request, verify the editable transcript, tap **Run** and review the named endpoint and proposed action. Use a test device and review any service charges before connecting.
