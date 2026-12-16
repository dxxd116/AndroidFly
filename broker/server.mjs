import { createHash, timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:http';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const OPENAI_URL = 'https://api.openai.com/v1/realtime/client_secrets';
const MAX_BODY = 4 * 1024;
const MAX_UPSTREAM_BODY = 64 * 1024;
const UPSTREAM_TIMEOUT_MS = 10_000;
const REQUESTS_PER_MINUTE = 30;
const MAX_IN_FLIGHT = 4;
const DEFAULT_MODEL = 'gpt-realtime-2.1';

const digest = (value) => createHash('sha256').update(value).digest();

function send(res, status, data, headers = {}) {
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    ...headers,
  });
  res.end(JSON.stringify(data));
}

function readRequest(req) {
  return new Promise((resolveBody, reject) => {
    let size = 0;
    let chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY) {
        chunks = [];
        resolveBody(null);
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolveBody(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
    req.on('aborted', () => reject(new Error('Request aborted')));
  });
}

async function readUpstream(response) {
  if (!response.body) return null;
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > MAX_UPSTREAM_BODY) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  return Buffer.concat(chunks).toString('utf8');
}

/** Only this trusted process holds the permanent key. Never include upstream bodies in errors. */
export async function issueClientSecret({ apiKey, model, seconds, signal, fetchImpl = fetch }) {
  const upstream = await fetchImpl(OPENAI_URL, {
    method: 'POST',
    headers: { Authorization: `Bearer ${apiKey}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      expires_after: { anchor: 'created_at', seconds },
      session: { type: 'realtime', model },
    }),
    redirect: 'error',
    signal,
  });
  if (!upstream.ok) {
    await upstream.body?.cancel();
    return { status: upstream.status };
  }
  const text = await readUpstream(upstream);
  const result = text === null ? null : JSON.parse(text);
  if (typeof result?.value !== 'string' || !/^ek_[!-~]{1,4093}$/.test(result.value) ||
      !Number.isSafeInteger(result.expires_at) || result.expires_at <= 0 || result.value.includes(apiKey)) {
    return { status: 502 };
  }
  return { status: 200, secret: { value: result.value, expires_at: result.expires_at } };
}

/** The injected fetch is a test seam; the upstream URL is fixed in this module. */
export function createBroker({ apiKey, clientToken, allowedModels = [DEFAULT_MODEL], fetchImpl = fetch }) {
  if (typeof apiKey !== 'string' || !/^[\x21-\x7e]{1,4096}$/.test(apiKey)) {
    throw new Error('OPENAI_API_KEY is required');
  }
  if (typeof clientToken !== 'string' || !/^[\x21-\x7e]{32,1024}$/.test(clientToken)) {
    throw new Error('BROKER_CLIENT_TOKEN must contain 32 to 1024 visible ASCII characters');
  }
  if (!Array.isArray(allowedModels) || allowedModels.length < 1 || allowedModels.length > 20 ||
      allowedModels.some((model) => typeof model !== 'string' || !/^[A-Za-z0-9._:-]{1,128}$/.test(model))) {
    throw new Error('ALLOWED_REALTIME_MODELS is invalid');
  }

  const models = new Set(allowedModels);
  const tokenDigest = digest(clientToken);
  const apiKeyDigest = digest(apiKey);
  if (timingSafeEqual(tokenDigest, apiKeyDigest)) {
    throw new Error('BROKER_CLIENT_TOKEN must differ from OPENAI_API_KEY');
  }
  let windowStart = performance.now();
  let windowRequests = 0;
  let inFlight = 0;

  const server = createServer({ maxHeaderSize: 8192, connectionsCheckingInterval: 1000 }, async (req, res) => {
    if (req.url !== '/token') {
      res.shouldKeepAlive = false;
      send(res, 404, { error: 'Not found' });
      return;
    }
    if (req.method !== 'POST') {
      res.shouldKeepAlive = false;
      send(res, 405, { error: 'Method not allowed' }, { Allow: 'POST' });
      return;
    }
    const now = performance.now();
    if (now - windowStart >= 60_000) {
      windowStart = now;
      windowRequests = 0;
    }
    windowRequests++;
    if (windowRequests > REQUESTS_PER_MINUTE) {
      res.shouldKeepAlive = false;
      send(res, 429, { error: 'Too many requests' }, { 'Retry-After': '60' });
      return;
    }

    const bearer = /^Bearer ([^\s]+)$/i.exec(req.headers.authorization ?? '');
    if (!bearer || !timingSafeEqual(digest(bearer[1]), tokenDigest)) {
      res.shouldKeepAlive = false;
      send(res, 401, { error: 'Unauthorized' }, { 'WWW-Authenticate': 'Bearer' });
      return;
    }
    if ((req.headers['content-type'] ?? '').split(';', 1)[0].trim().toLowerCase() !== 'application/json') {
      res.shouldKeepAlive = false;
      send(res, 415, { error: 'Expected application/json' });
      return;
    }
    if (Number(req.headers['content-length'] ?? 0) > MAX_BODY) {
      res.shouldKeepAlive = false;
      send(res, 413, { error: 'Request too large' });
      return;
    }

    let body;
    try {
      body = await readRequest(req);
    } catch {
      return;
    }
    if (body === null) {
      res.shouldKeepAlive = false;
      send(res, 413, { error: 'Request too large' });
      return;
    }
    let request;
    try {
      request = JSON.parse(body);
    } catch {
      send(res, 400, { error: 'Invalid request' });
      return;
    }
    if (!request || typeof request !== 'object' || Array.isArray(request) ||
        Object.keys(request).length !== 1 || typeof request.model !== 'string' || !models.has(request.model)) {
      send(res, 400, { error: 'Invalid request' });
      return;
    }
    if (inFlight >= MAX_IN_FLIGHT) {
      send(res, 503, { error: 'Broker busy' }, { 'Retry-After': '1' });
      return;
    }

    inFlight++;
    const disconnected = new AbortController();
    res.once('close', () => {
      if (!res.writableEnded) disconnected.abort();
    });
    const timeout = AbortSignal.timeout(UPSTREAM_TIMEOUT_MS);
    try {
      const { secret } = await issueClientSecret({
        apiKey, model: request.model, seconds: 60, fetchImpl,
        signal: AbortSignal.any([timeout, disconnected.signal]),
      });
      if (!secret || timingSafeEqual(digest(secret.value), tokenDigest)) {
        send(res, 502, { error: 'Token service unavailable' });
        return;
      }
      send(res, 200, secret);
    } catch {
      if (!disconnected.signal.aborted) {
        send(res, timeout.aborted ? 504 : 502, { error: 'Token service unavailable' });
      }
    } finally {
      inFlight--;
    }
  });
  server.headersTimeout = 5_000;
  server.requestTimeout = 10_000;
  server.keepAliveTimeout = 5_000;
  server.maxRequestsPerSocket = 50;
  server.maxConnections = 100;
  return server;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const portText = process.env.PORT ?? '8787';
    if (!/^\d+$/.test(portText) || Number(portText) < 1 || Number(portText) > 65535) {
      throw new Error('PORT must be between 1 and 65535');
    }
    const server = createBroker({
      apiKey: process.env.OPENAI_API_KEY,
      clientToken: process.env.BROKER_CLIENT_TOKEN,
      allowedModels: (process.env.ALLOWED_REALTIME_MODELS ?? DEFAULT_MODEL).split(',').map((model) => model.trim()),
    });
    server.listen(Number(portText), '127.0.0.1', () => {
      console.log(`Token broker listening on http://127.0.0.1:${portText}/token`);
    });
    server.on('error', () => {
      console.error('Unable to start the token broker');
      process.exitCode = 1;
    });
  } catch (error) {
    console.error(`Invalid broker configuration: ${error.message}`);
    process.exitCode = 1;
  }
}
