# AndroidFly

AndroidFly is a native Android assistant. Speak or type an instruction, watch the next target light up, then pause, redirect or stop from the floating controls. Use Local for common English and Chinese commands, reviewed Realtime for one step at a time, or [Live control](docs/LIVE.md) to navigate and switch apps by voice. Live uses fresh app images and lets you interrupt by voice.

This is an independent implementation inspired by [Skydive](https://openai.com/index/meet-skydive/). The [starting revision of AndroidFly](https://github.com/dxxd116/AndroidFly/tree/7d89f3a558d6fcde1bacde9baecfb4842cba9186) had a license and ignore rules. The [implementation plan](docs/PLAN.md) describes the Android architecture and scope.

| Choose Live control | Describe the task | Review sharing before starting |
| --- | --- | --- |
| ![AndroidFly home with version and Live control](docs/screenshots/live-home.png) | ![Live starts with an optional instruction and automatic app choice](docs/screenshots/live-target.png) | ![Spoken feedback, sharing details and Start Live](docs/screenshots/live-ready.png) |

**[Live control](docs/LIVE.md)** sends your request and available app names to the selected Realtime model. It picks an app, then chooses one action at a time from the current screenshot and filtered accessibility tree. Follow-ups stay in that app until the model requests a switch or you pick another one. If a screen tap is covered or has no visible effect, the model gets a fresh look with the original request. You can speak naturally. New speech suspends pending actions. [See the Xiaomi and emulator results](docs/TESTING.md#live-verification).

Try “Send myself an afternoon greeting in WeChat.” Live can compose a draft and show the chat name and message for [voice confirmation](docs/LIVE.md#review-a-wechat-message). You can ask it to change the wording. Check the recipient and latest draft before saying “Send it” or “确认发送”.

## Try it

1. Install the ARM64 preview or build a debug APK. Android 9 or later is required.
2. Open AndroidFly and tap **Enable phone control**. If you see the **Set up** button, it opens the same guide. Read the disclosure. In Android accessibility settings, select **AndroidFly** under downloaded or installed apps and turn on the service. The home screen shows **Ready** when connected.
3. Start with **Local**. Type **Open Clock and tap Stopwatch** or choose an example. Tap **Run**. No provider account is needed for local commands.
4. For voice, tap the microphone and grant access while using the app. Speak, tap **Finish** if needed, then review or edit the transcript before tapping **Run**. In the ARM64 preview with bundled speech, **Settings → Local voice input → On device** handles Mandarin and English offline for up to 20 seconds. Choose **Android service** for the system recognizer, which may use a network service. The small build uses the Android service only.
5. For automatic app control on Android 10 or later, open **Live control**, check the Realtime provider and review sharing. Type a starting instruction or leave it blank and tap **Start Live**. When you see **Listening**, try “Show my alarms.” Live can pick Clock without you naming it. [Try the Clock walkthrough](docs/LIVE.md).
6. In **Settings**, optionally enable **Floating shortcut** or add the **AndroidFly** Quick Settings tile. Either opens a small command box over the current app. Drag the floating icon or the title of the task bar to move it.

**Switch apps in the same call.** Describe your next task, say “Open WeChat” or “切换到微信”, or tap **Apps** on the floating bar to pick one yourself. The newly selected app’s screen can be shared with the provider. Choosing manually clears the old task and waits for a new instruction. [How app switching works](docs/LIVE.md#switch-apps).

**Live keeps listening between requests.** Tap **Pause** to mute. Tap **Resume** on the floating bar or AndroidFly home screen to bring the selected app back and continue the same call. Tap **Stop** to end control. If AndroidFly cannot verify a step, it waits for your next instruction without repeating the input. With Chrome selected, try “Open google.com.” AndroidFly can offer the requested website as one direct navigation choice.

Use the pencil to edit a reviewed command. Manual touches during a task can pause it. While Live is waiting for its first request, you can tap a field to open the keyboard. Stopping cannot undo a step already delivered to an app. To turn off phone control, disable AndroidFly in Android accessibility settings.

### Local commands

| What you want | Example |
| --- | --- |
| Launch an app and follow a label | `Open Clock and tap Stopwatch` |
| Search and highlight a result | `Open Settings, search for battery, then point to Battery Saver reminders` |
| Guide without tapping | `Open Settings and point to Display` |
| Wait for a control | `Wait for Search, then tap Search` |
| Fill a field | `Type “tea and coffee” into Search` |
| Navigate | `Scroll down, then go back` or `Go home` |
| Use Chinese | `打开设置，然后点击显示` or `打开时钟，然后点击秒表` |

Use the app name on your launcher and the visible control labels. Put text containing commas or “and” inside quotes. A task has a 16-action budget, including intermediate search actions. The labels and results in Settings differ by Android version and manufacturer. Keyboard submission requires Android 11 or later and support from the field.

## Choose a Realtime provider

Tap the **Local** menu on the command box or use **Settings → Model provider**. OpenAI is the initial Realtime provider. Local mode starts without credentials.

- **OpenAI Realtime** defaults to **API key** for new setups. [Save a personal key](docs/PROVIDERS.md#save-a-personal-api-key) once to connect directly from your phone. [OpenAI recommends server-side storage](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety). A compromised phone could use the key despite encryption. To keep the key on your Mac, choose **[USB Mac](docs/OPENAI-USB.md)**.
- **Custom WebRTC** accepts an HTTPS offer endpoint, model ID, data-channel label, optional bearer token and either raw SDP or multipart signaling. The shipped event adapter expects OpenAI-compatible Realtime JSON. A different wire protocol needs an adapter. See the [provider guide](docs/PROVIDERS.md).
- **Test connection** negotiates WebRTC and configures the data channel without starting audio or sending a task. A provider can charge for a session. Tap **Save key & use OpenAI** when adding a key, or **Use OpenAI Realtime** or **Use Custom WebRTC** to activate a configured profile.

Provider settings are separate. USB pairing, custom bearer tokens and custom URLs with a query string live in process memory. **Clear temporary credentials** removes those values. A saved OpenAI key stays encrypted until you select **API key → Remove**. The saved OpenAI profile can reopen after a restart. Switching to Local stops pending Realtime tasks and keeps the command box local.

## What the app can see and do

- The accessibility service reads visible controls for an active request and can launch apps, tap named controls, set text, submit a focused field, scroll, point, go back and return home. Phone control works without a connected computer, root or a screen recorder.
- In reviewed Realtime mode **Share** permits the request, launchable app names and filtered screen labels from the named app to go to the chosen endpoint for this task. AndroidFly asks again for each new app. **Allow** approves one reviewed action. Model taps, typing and submissions require review. Local switches, sensitive labels, overwrites and non-search submissions also prompt.
- **Live control** streams microphone audio while listening, even when the first instruction is typed. For app selection the provider gets the eligible launcher names and temporary choice IDs. AndroidFly keeps the package mapping local. It shares on-demand app images and a filtered accessibility tree only after verifying the chosen app. It can navigate automatically and asks for review when required. Live waits if another app covers the selected one. The floating controls and the foreground notification can end the session.
- In the regular command box, Realtime streams audio only during voice capture. Typing and tapping **Run** keeps the microphone off. AndroidFly keeps the current task and draft in memory. The receiving provider, the system recognizer and target apps have their own data policies.
- Password fields, known protected system screens and a locked phone block control. AndroidFly cannot recognize every personal label or consequential button. Review the screen before approving. Handle authentication, payments and sensitive actions yourself.
- Local and reviewed tasks rely on accessibility labels. Live can also propose a tap or swipe on an image, subject to additional checks. Hidden controls, games, custom views and protected screens may still be inaccessible. No mode streams continuous video.

## Build and verify

Use JDK 17 or 21, Android SDK Platform 36, Build Tools 36.0.0 and the checked-in Gradle wrapper. Point `ANDROID_HOME` or the untracked `local.properties` file at the SDK. The first build needs access to Google Maven, Maven Central and Gradle.

```sh
./gradlew :app:assembleDebug :app:assemblePreview
./gradlew :engine:test :app:testDebugUnitTest :app:lintDebug
node --test broker/*.test.mjs
```

For the Xiaomi-compatible preview with on-device speech, run the following from the repository root. The standard-library Python script verifies the speech runtime and model downloads, then stages them under the ignored `.gradle/` directory. No Python packages are required.

```sh
python3 tools/prepare_voice.py
./gradlew -PofflineVoice :app:assemblePreview
```

This optional build uses [SenseVoice-Small](https://github.com/FunAudioLLM/SenseVoice) by FunAudioLLM / Alibaba Group and the [sherpa-onnx Android runtime](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3). The quantized model, vocabulary and native libraries bring the ARM64 APK to about 190 MiB. See the [included licenses](app/src/bundled/assets/licenses) and [Xiaomi test guide](docs/XIAOMI-VOICE.md).

A local preview bundle in `dist/` can include the installable APK, captioned emulator walkthroughs and `SHA256SUMS`. These files are excluded from version control. Verify a bundle with `shasum -a 256 -c SHA256SUMS` from that directory.

The universal debug build is at `app/build/outputs/apk/debug/app-debug.apk`. The smaller ARM64 build is at `app/build/outputs/apk/preview/app-preview.apk`. The preview is optimized and signed with the local debug key for testing. A distribution release needs your own signing configuration. The Node.js helper tests require version 22 or newer. See [device tests and verification](docs/TESTING.md).

## Architecture

```mermaid
flowchart TD
    UI["Compose command box and floating controls"] --> Local["Local command parser"]
    UI --> Voice["SenseVoice, Android speech service or WebRTC"]
    Voice --> UI
    UI --> Planner["Realtime screen planner"]
    Planner <--> Session["Event adapter and WebRTC session"]
    Session <--> Peer["Native peer and HTTPS signaling"]
    Peer <--> Provider["Selected Realtime service"]
    Local --> Runner["Task runner and review policy"]
    Planner --> Runner
    Runner <--> Driver["Accessibility driver and target validation"]
    Driver <--> Apps["Foreground Android app"]
    Runner --> UI
    UI --> Live["Live session and interruption handling"]
    Live <--> Choice["App names and one app choice before capture"]
    Choice <--> Peer
    Live <--> Visual["Image, control hints and one proposed action"]
    Visual <--> Peer
    Live --> Policy["Local checks, review and verification"]
    Policy <--> Driver
    Apps --> Frames["Window capture or authorized projection"]
    Frames --> Visual
    Live --> UI
```

The [JVM engine](engine/src/main/kotlin/dev/androidfly/engine) owns planning, policy, verification and the provider protocol. The [Android application](app/src/main/java/dev/androidfly) owns UI, permission lifecycle, accessibility and native media. The [USB Mac helper](broker/usb-mac.mjs) sets up calls over USB. It receives no audio, instructions or screen content from the app.

[AndroidFly MIT license](LICENSE) · [Optional speech component licenses](app/src/bundled/assets/licenses)
