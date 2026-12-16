# Realtime client-secret broker

For the AndroidFly app, use [USB Mac](../docs/OPENAI-USB.md) to keep your project key on a paired Mac, or [save an API key](../docs/PROVIDERS.md#save-a-personal-api-key) on a trusted phone.

The standalone Node.js 22+ service below and the `client-secret.mjs` utility are for separate clients. AndroidFly 0.3.3 does not use them. The service exchanges an authenticated request for an OpenAI Realtime client secret and keeps the OpenAI API key on the server.

## Run

Generate a random client token (for example, `openssl rand -hex 32`) and supply both credentials through your server's secret manager or environment.

```sh
export OPENAI_API_KEY='<server-side OpenAI API key>'
export BROKER_CLIENT_TOKEN='<random token of at least 32 visible ASCII characters>'
node broker/server.mjs
```

The service listens only on `127.0.0.1:8787`. Set `PORT` to change the port. The reverse proxy must terminate HTTPS, forward `POST /token` and the `Authorization` header to that loopback address, and avoid logging credentials, request bodies, or response bodies. Keep the plain HTTP listener private. This reference does not provision a server, proxy, or certificate.

`ALLOWED_REALTIME_MODELS` can supply a comma-separated allowlist. The default is `gpt-realtime-2.1`. Model names are limited to 128 letters, digits, `.`, `_`, `:`, or `-`, with at most 20 models.

Once the service is running, check that it can issue a client secret.

```sh
curl -X POST http://127.0.0.1:8787/token \
  -H "Authorization: Bearer $BROKER_CLIENT_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-realtime-2.1"}' \
  --output /dev/null --write-out 'HTTP %{http_code}\n'
```

The example discards the secret and prints the status. A successful response contains only `{ "value": "…", "expires_at": 1234567890 }` and has `Cache-Control: no-store`. The broker requests a 60-second client-secret lifetime. Check the returned expiry. A client secret can create multiple sessions until it expires. Error responses contain a generic message and never forward an upstream error body.

## Limits

- Every instance accepts at most 30 `/token` requests per minute, including failed authentication, and at most four concurrent upstream calls. These limits are shared across clients, reset on restart, and are not coordinated across instances. Apply additional limits at the proxy as needed.
- Request bodies are limited to 4 KiB, upstream responses to 64 KiB, and the OpenAI call to 10 seconds. The service does not trust forwarded client IP headers.
- Anyone holding the shared bearer token can request client secrets and incur API costs. Protect and rotate it, restrict access at the proxy, and configure appropriate OpenAI account limits.
- The allowlist applies only when this broker issues a secret. OpenAI documents that a connecting client may override attached session configuration, so do not rely on this allowlist as a hard model or spending boundary.

See the OpenAI [WebRTC guide](https://developers.openai.com/api/docs/guides/realtime-webrtc) and the [client secret reference](https://developers.openai.com/api/reference/resources/realtime/subresources/client_secrets/methods/create).

## Test

```sh
node --test broker/*.test.mjs
```

The tests use fake upstream responses and do not make OpenAI calls or require keys. The USB TLS tests use OpenSSL 3 to create local test certificates.
