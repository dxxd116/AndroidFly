import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:https';

const OPENAI_URL = 'https://api.openai.com/v1/realtime/calls';
const MAX_SDP_BYTES = 256 * 1024;
const MAX_REQUESTS = 32;
const MAX_IN_FLIGHT = 4;
const UPSTREAM_TIMEOUT_MS = 20_000;

const digest = (value) => createHash('sha256').update(value).digest();

function send(res, status, body) {
  res.shouldKeepAlive = false;
  res.writeHead(status, {
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    Connection: 'close',
    ...(body === undefined ? {} : { 'Content-Type': 'application/sdp' }),
  });
  res.end(body);
}

// Check the SDP envelope used by the WebRTC peer, rather than interpreting its contents.
function validSdp(bytes) {
  let text;
  try {
    text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
  } catch {
    return false;
  }
  if (/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(text) || /\r(?!\n)/.test(text)) return false;
  const lines = text.split(/\r?\n/);
  const firstMedia = lines.findIndex((line) => line.startsWith('m='));
  if (lines[0] !== 'v=0' || !/^o=\S+(?:[ \t]+\S+){5}$/.test(lines[1] ?? '') ||
      !/^s=.+$/.test(lines[2] ?? '') || firstMedia < 4 ||
      !lines.slice(3, firstMedia).some((line) => /^t=\d+[ \t]+\d+$/.test(line)) ||
      lines.some((line, index) => !(index === lines.length - 1 && line === '') && !/^[a-z]=/.test(line))) {
    return false;
  }
  return /^m=audio[ \t]+\d{1,5}[ \t]+\S+[ \t]+\S+/m.test(text) &&
    /^m=application[ \t]+\d{1,5}[ \t]+\S+[ \t]+\S+/m.test(text);
}

function readRequest(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_SDP_BYTES) {
        chunks.length = 0;
        resolve(null);
      } else {
        chunks.push(chunk);
      }
    });
    req.once('end', () => resolve(Buffer.concat(chunks)));
    req.once('error', reject);
    req.once('aborted', () => reject(new Error('Request aborted')));
  });
}

async function readAnswer(response) {
  if (!response.body) return null;
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) return Buffer.concat(chunks);
    size += value.byteLength;
    if (size > MAX_SDP_BYTES) {
      reader.cancel().catch(() => {});
      return null;
    }
    chunks.push(value);
  }
}

/** Create the single-model local signaling endpoint; the caller owns listening and expiry. */
export function createUsbServer({ apiKey, token, tls, model, fetchImpl = fetch, report = () => {} }) {
  if (typeof apiKey !== 'string' || !/^[\x21-\x7e]{1,4096}$/.test(apiKey)) {
    throw new Error('Invalid OpenAI API key');
  }
  if (typeof token !== 'string' || !/^[0-9a-f]{64}$/.test(token)) {
    throw new Error('Invalid USB bearer');
  }
  if (timingSafeEqual(digest(apiKey), digest(token))) {
    throw new Error('USB bearer must differ from the API key');
  }
  if (typeof model !== 'string' || !/^[A-Za-z0-9._:-]{1,128}$/.test(model) || model.includes(apiKey)) {
    throw new Error('Invalid realtime model');
  }
  if (!tls || typeof tls.key !== 'string' || typeof tls.cert !== 'string' || !tls.key || !tls.cert) {
    throw new Error('Invalid TLS credentials');
  }
  if (typeof fetchImpl !== 'function' || typeof report !== 'function') {
    throw new Error('Invalid server callback');
  }

  const target = `/call?model=${encodeURIComponent(model)}`;
  const tokenDigest = digest(token);
  let requests = 0;
  let inFlight = 0;
  const server = createServer({ key: tls.key, cert: tls.cert, maxHeaderSize: 8192, connectionsCheckingInterval: 1000 }, async (req, res) => {
    requests++;
    if (requests > MAX_REQUESTS) {
      send(res, 429);
      return;
    }
    if (!['127.0.0.1', '::ffff:127.0.0.1', '::1'].includes(req.socket.remoteAddress) ||
        req.headers.host !== `127.0.0.1:${req.socket.localPort}`) {
      send(res, 403);
      return;
    }
    if (req.url !== target) {
      send(res, 404);
      return;
    }
    if (req.method !== 'POST') {
      send(res, 405);
      return;
    }
    const bearer = /^Bearer ([^\s]+)$/i.exec(req.headers.authorization ?? '')?.[1] ?? '';
    if (!timingSafeEqual(digest(bearer), tokenDigest)) {
      send(res, 401);
      return;
    }
    if ((req.headers['content-type'] ?? '').split(';', 1)[0].trim().toLowerCase() !== 'application/sdp' ||
        (req.headers['content-encoding'] && req.headers['content-encoding'].toLowerCase() !== 'identity')) {
      send(res, 415);
      return;
    }
    if (Number(req.headers['content-length'] ?? 0) > MAX_SDP_BYTES) {
      send(res, 413);
      return;
    }
    if (inFlight >= MAX_IN_FLIGHT) {
      send(res, 503);
      return;
    }

    inFlight++;
    const disconnected = new AbortController();
    res.once('close', () => {
      if (!res.writableEnded) disconnected.abort();
    });
    try {
      const offer = await readRequest(req);
      if (disconnected.signal.aborted) return;
      if (offer === null) {
        send(res, 413);
        return;
      }
      if (!validSdp(offer)) {
        send(res, 400);
        return;
      }

      const boundary = `AndroidFly-${randomBytes(24).toString('hex')}`;
      const multipart = Buffer.concat([
        Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="sdp"\r\nContent-Type: application/sdp\r\n\r\n`),
        offer,
        Buffer.from(`\r\n--${boundary}\r\nContent-Disposition: form-data; name="session"\r\nContent-Type: application/json\r\n\r\n${JSON.stringify({ type: 'realtime', model })}\r\n--${boundary}--\r\n`),
      ]);
      const timeout = AbortSignal.timeout(UPSTREAM_TIMEOUT_MS);
      let upstreamStatus = 0;
      try {
        const upstream = await fetchImpl(OPENAI_URL, {
          method: 'POST',
          headers: {
            Authorization: `Bearer ${apiKey}`,
            'Content-Type': `multipart/form-data; boundary=${boundary}`,
            Accept: 'application/sdp',
            'Cache-Control': 'no-store',
          },
          body: multipart,
          // Inspect but never follow redirects so their HTTP status remains diagnosable.
          redirect: 'manual',
          signal: AbortSignal.any([timeout, disconnected.signal]),
        });
        upstreamStatus = upstream.status;
        if (!upstream.ok) {
          upstream.body?.cancel().catch(() => {});
          send(res, upstream.status >= 400 && upstream.status <= 599 ? upstream.status : 502);
          return;
        }
        // The live calls endpoint also returns raw SDP as text/plain. Both forms must
        // pass the same size, SDP structure and credential checks before forwarding.
        const mediaType = (upstream.headers.get('content-type') ?? '').split(';', 1)[0].trim().toLowerCase();
        if (!['application/sdp', 'text/plain'].includes(mediaType) ||
            Number(upstream.headers.get('content-length') ?? 0) > MAX_SDP_BYTES) {
          upstream.body?.cancel().catch(() => {});
          send(res, 502);
          return;
        }
        const answer = await readAnswer(upstream);
        if (answer === null || !validSdp(answer) || answer.includes(apiKey) || answer.includes(token)) {
          send(res, 502);
          return;
        }
        send(res, 200, answer);
      } catch {
        upstreamStatus = 0;
        if (!disconnected.signal.aborted && !res.destroyed) send(res, timeout.aborted ? 504 : 502);
      } finally {
        // The callback receives no request, response body, URL, credentials, or exception.
        try { report(upstreamStatus); } catch { /* A diagnostic callback cannot break signaling. */ }
      }
    } catch {
      // A client can disconnect while uploading; no details are safe or useful to report.
      if (!res.destroyed) send(res, 400);
    } finally {
      inFlight--;
    }
  });
  server.headersTimeout = 5_000;
  server.requestTimeout = 10_000;
  server.keepAliveTimeout = 2_000;
  server.maxRequestsPerSocket = MAX_REQUESTS;
  server.maxConnections = 32;
  return server;
}
