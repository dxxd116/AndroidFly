# Personal OpenAI key support

## Plan

1. Make API key the default in the OpenAI connection selector. Keep USB Mac and Custom WebRTC available. Keep the long-lived credential out of provider profiles, command text, URLs, logs, backups and saved UI state.
2. Save only on explicit request. Mask input, block screen capture on that page, offer replacement and deletion, and indicate when the key is saved. Store authenticated ciphertext in private no-backup storage using an Android Keystore AES key. New or replaced keys must survive an app restart. Declining to save must leave the current key intact.
3. Restrict key resolution to validated OpenAI call setup with a fixed HTTPS destination, no redirects and a multipart SDP and model request. Use one path for testing, reviewed tasks, speech and Live. Keep all other providers isolated. Never save an API key in regular preferences.
4. Verify with fake credentials, a mock connection, real Android Keystore and a muted emulator. Test cold restart, a failed replacement, removal and provider switching. Run unit tests, Android tests, lint and packaging. Verify the in-place update on the Xiaomi. Only the device owner should enter a real key.

## References

[OpenAI call creation](https://developers.openai.com/api/reference/resources/realtime/subresources/calls/methods/create/) accepts a project key. [OpenAI key safety guidance](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety) recommends server-side storage. Local storage is an opt-in convenience for one person's trusted phone. [Android Keystore](https://developer.android.com/privacy-and-security/keystore) protects the encryption key. When setting up a call the app must still access the decrypted API key, and a compromised phone may expose it.
