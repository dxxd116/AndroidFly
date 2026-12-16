# OpenAI Realtime over a USB-connected Mac

## Pair a Xiaomi phone with a Mac

AndroidFly 0.1.2 and later can use a Mac to set up each OpenAI call without copying any keys to the phone. For a standalone connection, use a [saved personal key](PROVIDERS.md#save-a-personal-api-key). USB pairing requires a Mac, Node.js 24.5 or later, OpenSSL 3, Android platform-tools and a USB debugging connection explicitly approved on the phone.

1. In AndroidFly open **OpenAI Realtime → USB Mac** and keep that screen visible.
2. On the Mac run `adb devices` and choose the intended serial. From the repository run `node --use-env-proxy broker/usb-mac.mjs DEVICE_SERIAL`. Replace `DEVICE_SERIAL` with the actual serial. The helper reads `OPENAI_API_KEY` if set, otherwise a masked dialog asks for the project key. Keep the key off the phone.
3. Wait for **Pairing code received**. If needed, reopen **USB Mac** and enter `pair` in the helper terminal. Set the same model in the app and helper, initially `gpt-realtime-2.1`. Use `ANDROIDFLY_REALTIME_MODEL` to select another allowed ID on the Mac.
4. Optionally choose **Test connection**. This opens a separate session. A live WebRTC session can incur API charges. The pairing code alone proves only that the foreground app accepted the Mac's invitation. A successful WebRTC test also requires network access from the phone to the media endpoint.
5. Choose **Use OpenAI Realtime**. To speak continuously, open [Live control](LIVE.md), select one app, review the sharing notice and tap **Start Live**. For a reviewed command, use the regular microphone and **Run**. To finish, switch back to **Local**, clear temporary credentials, and type `stop` in the helper terminal. The helper expires after 15 minutes. Closing it prevents new calls. End any existing WebRTC session separately in AndroidFly.

**Reconnecting after expiry**  The phone can still show **Pairing code received** for a closed helper. Reopen the **USB Mac** page and start the helper again. Wait for the Mac to report a fresh pairing before starting another call.

For a no-charge check, add `--check` to the helper command. It uses no key and never contacts OpenAI. Tap **Test connection**. The Mac should report **USB CHECK OK** and the phone should report HTTP 503. The intentional error proves the test cannot be mistaken for a live connection. This mode stops automatically after three minutes.

<img src="screenshots/usb-mac.png" width="280" alt="AndroidFly confirms the USB Mac pairing code was received">

## Goal and design

The phone and Mac each need a working network path. The Mac sends the initial session description via the [OpenAI unified WebRTC call flow](https://developers.openai.com/api/reference/resources/realtime/subresources/calls/methods/create/) and returns the answer over USB. The phone then connects to the media endpoint directly. The helper accepts raw answers labeled `application/sdp` or `text/plain` and verifies the size, SDP structure and absence of credentials before forwarding them.

1. Add an explicit **USB Mac** connection choice to the OpenAI profile. Use the same native peer, session, review gates and task runner. The helper handles only the initial SDP offer and answer. Media and control events still require a working WebRTC path to OpenAI.
2. Start an expiring loopback-only HTTPS helper on a trusted Mac. The Mac accepts a permanent key in a masked local dialog or through its environment. An ADB reverse mapping exposes only the chosen port to the selected test device. Do not change system proxies, install a CA or share a key in chat. Discard pairing credentials when the process exits.
3. Pair with a temporary locally generated code. Only the OpenAI USB option accepts this code. The client pins the exact leaf certificate on that one connection, preserves hostname checking, and limits the destination to the loopback HTTPS endpoint. The Mac checks the bearer, model and SDP envelope before sending a fixed multipart request to OpenAI.
4. Validate the helper, TLS checks, UI lifecycle and authentication offline. Run a connection test without microphone access, then a user-spoken Clock task with explicit screen-sharing and action reviews. Record each step separately. A synthetic exchange cannot verify a live OpenAI session.

## Local protocol

A pairing consists of `af1_<port>_<certificate SHA-256>_<random bearer>`. Both binary fields are lowercase, 64-character hex strings. The port is 1024–65535. The digest covers the DER leaf certificate. The bearer is 32 random bytes and has no relationship to the OpenAI key. The client sends raw `application/sdp` to `https://127.0.0.1:<port>/call?model=<id>` with that bearer. The reply is an SDP answer. The server accepts one configured model and only contacts `https://api.openai.com/v1/realtime/calls`.
