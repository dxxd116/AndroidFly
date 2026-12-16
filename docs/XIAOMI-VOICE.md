# Xiaomi voice support

For continuous voice input, visual navigation and spoken interruption, see [Live control](LIVE.md) and the [0.3.0 device results](TESTING.md#live-verification). The earlier command-box tests below use a separate editable draft and **Run**.

On a Xiaomi 12 Pro running Android 15 with Chinese system language, the 0.1.0 text test opened 时钟 and selected 秒表. The Android speech API reported no selected recognition service after microphone permission was granted. An installed service can advertise recognition while having no usable recognizer.

## Using 0.1.1

In **Local** mode, tap the microphone and read the notice. Allow audio while using the app, speak, then tap **Finish**. Review the words in the command box. **Run** is a separate step. If you grant one-time microphone permission, Android may ask again on a later visit.

**Settings → Local voice input** controls speech for local commands. The bundled build defaults to **On device** with automatic language detection. Choose **中文** or **English** if the language of a short command is unclear. The **Android service** choice uses Android’s configured recognizer, which may require a network connection. The smaller build relies on that service.

The local model is [SenseVoice-Small](https://github.com/FunAudioLLM/SenseVoice) by FunAudioLLM / Alibaba Group, using the [sherpa-onnx runtime](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3). See the [source and licenses](../app/src/bundled/assets/licenses). Build with `python3 tools/prepare_voice.py` and `./gradlew -PofflineVoice :app:assemblePreview`. The script checks SHA-256 digests of both downloads and extracts only the model and token file.

## Microphone lifecycle

The editor holds one foreground utterance in memory. AudioRecord captures mono 16 kHz PCM16. Finish, Cancel, leaving the editor and a 20-second limit end recording. The capture step rejects silence and releases the recorder before passing normalized samples to the recognizer. The model loads on a worker thread and is released after each utterance. Processing can take several seconds. Cancellation drops late results, even if a pending native decode finishes later. Local audio is not written to files or sent to an endpoint.

Realtime input uses the selected provider's WebRTC session. A separate microphone notice identifies the endpoint. Switching local recognition settings leaves both Realtime profiles intact.

## Earlier 0.1.1 device verification on 16 December 2026

A user-approved in-place update installed the ARM64 preview as version code 2. The installed package matched the local APK’s SHA-256 digest and kept AndroidFly accessibility access. The local test used a one-time microphone grant and no cloud account.

| Input | Observed on the Xiaomi |
| --- | --- |
| Spoken Mandarin | The microphone captured a real utterance. The editor displayed `打开设置`. Run opened the Android Settings main activity. Returning to AndroidFly showed **Done** and **Open 设置**. |
| English text | The `Open Clock and tap Stopwatch` example opened 时钟. On the first run the tab changed from 闹钟 to 秒表. A repeat on 0.1.1 verified the selected tab and reported **Already selected “Stopwatch”**. |
| Readiness | AndroidFly returned to **Local** and **Ready**. No alarm was changed and the stopwatch was not started. |

English speech was tested using synthetic audio on the emulator. This device check did not use a live OpenAI or custom provider. The Android 17 checks and how to reproduce them are in the [verification guide](TESTING.md).
