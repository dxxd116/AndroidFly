import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer as createHttpServer } from 'node:http';
import { request as httpsRequest } from 'node:https';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, test } from 'node:test';
import { createUsbServer } from './usb-server.mjs';

const API_KEY = 'sk-test-private-server-key-0123456789';
const TOKEN = '0123456789abcdef'.repeat(4);
const MODEL = 'gpt-realtime-2.1';
const LIMIT = 256 * 1024;
const OFFER = [
  'v=0', 'o=- 0 0 IN IP4 127.0.0.1', 's=-', 't=0 0',
  'm=audio 9 UDP/TLS/RTP/SAVPF 111', 'a=mid:0',
  'm=application 9 UDP/DTLS/SCTP webrtc-datachannel', 'a=mid:1', '',
].join('\r\n');
const ANSWER = OFFER.replace('a=mid:1', 'a=mid:answer');
let tls;
let directory;

before(() => {
  directory = mkdtempSync(join(tmpdir(), 'androidfly-usb-test-'));
  const keyPath = join(directory, 'key.pem');
  const certPath = join(directory, 'cert.pem');
  execFileSync('openssl', [
    'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1',
    '-keyout', keyPath, '-out', certPath,
  ], { stdio: 'ignore' });
  tls = { key: readFileSync(keyPath, 'utf8'), cert: readFileSync(certPath, 'utf8') };
});

after(() => rmSync(directory, { recursive: true, force: true }));

async function launch(t, options = {}) {
  const server = createUsbServer({ apiKey: API_KEY, token: TOKEN, tls, model: MODEL, ...options });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  t.after(() => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())));
  return server;
}

function call(server, { method = 'POST', path = `/call?model=${MODEL}`, token = TOKEN,
  body = OFFER, headers = {}, ca = tls.cert, servername } = {}) {
  return new Promise((resolve, reject) => {
    const req = httpsRequest({
      hostname: '127.0.0.1', port: server.address().port, path, method, ca, servername,
      headers: {
        'Content-Type': 'application/sdp',
        ...(token === null ? {} : { Authorization: `Bearer ${token}` }),
        ...headers,
      },
    }, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.once('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) }));
      res.once('error', reject);
    });
    req.once('error', reject);
    req.end(body);
  });
}

function sdpResponse(body = ANSWER, options = {}) {
  return new Response(body, { ...options, headers: { 'Content-Type': 'application/sdp', ...options.headers } });
}

test('validates its configuration and does not start listening', () => {
  const valid = { apiKey: API_KEY, token: TOKEN, tls, model: MODEL };
  const server = createUsbServer(valid);
  assert.equal(server.listening, false);
  assert.throws(() => createUsbServer({ ...valid, apiKey: 'has a space' }), /API key/);
  assert.throws(() => createUsbServer({ ...valid, token: TOKEN.toUpperCase() }), /bearer/);
  assert.throws(() => createUsbServer({ ...valid, token: 'short' }), /bearer/);
  assert.throws(() => createUsbServer({ ...valid, apiKey: TOKEN }), /differ/);
  assert.throws(() => createUsbServer({ ...valid, model: 'another model' }), /model/);
  assert.throws(() => createUsbServer({ ...valid, model: API_KEY }), /model/);
  assert.throws(() => createUsbServer({ ...valid, tls: { key: '', cert: tls.cert } }), /TLS/);
  assert.throws(() => createUsbServer({ ...valid, report: 'not a function' }), /callback/);
});

test('performs the fixed multipart exchange and keeps the key server-side', async (t) => {
  const seen = [];
  const reports = [];
  const server = await launch(t, {
    fetchImpl: async (url, options) => { seen.push({ url, options }); return sdpResponse(); },
    report: (...args) => reports.push(args),
  });
  const result = await call(server);
  assert.equal(result.status, 200);
  assert.equal(result.body.toString(), ANSWER);
  assert.equal(result.headers['content-type'], 'application/sdp');
  assert.equal(result.headers['cache-control'], 'no-store');
  assert.equal(result.body.includes(API_KEY), false);
  assert.equal(JSON.stringify(result.headers).includes(API_KEY), false);
  assert.deepEqual(reports, [[200]]);
  assert.equal(seen.length, 1);
  const { url, options } = seen[0];
  assert.equal(url, 'https://api.openai.com/v1/realtime/calls');
  assert.equal(options.method, 'POST');
  assert.equal(options.redirect, 'manual');
  assert.equal(options.headers.Authorization, `Bearer ${API_KEY}`);
  assert.equal(options.headers.Accept, 'application/sdp');
  assert.equal(options.headers['Cache-Control'], 'no-store');
  assert.equal(options.signal.aborted, false);
  const boundary = /^multipart\/form-data; boundary=(AndroidFly-[0-9a-f]{48})$/.exec(options.headers['Content-Type'])?.[1];
  assert.ok(boundary);
  assert.equal(options.body.toString(),
    `--${boundary}\r\nContent-Disposition: form-data; name="sdp"\r\nContent-Type: application/sdp\r\n\r\n${OFFER}\r\n` +
    `--${boundary}\r\nContent-Disposition: form-data; name="session"\r\nContent-Type: application/json\r\n\r\n` +
    `${JSON.stringify({ type: 'realtime', model: MODEL })}\r\n--${boundary}--\r\n`);
  assert.equal(options.body.includes(TOKEN), false);
  assert.equal(options.body.includes(API_KEY), false);
});

test('accepts only the exact authenticated loopback route and a valid SDP envelope', async (t) => {
  let calls = 0;
  const server = await launch(t, { fetchImpl: async () => { calls++; return sdpResponse(); } });
  const invalid = [
    [{ token: null }, 401],
    [{ token: 'f'.repeat(64) }, 401],
    [{ token: TOKEN.toUpperCase() }, 401],
    [{ method: 'GET' }, 405],
    [{ path: '/call' }, 404],
    [{ path: `/call?model=${MODEL}&extra=1` }, 404],
    [{ path: `/call?model=${MODEL}&model=${MODEL}` }, 404],
    [{ path: '/call?model=other' }, 404],
    [{ headers: { Host: 'evil.example' }, servername: '' }, 403],
    [{ headers: { 'Content-Type': 'application/json' } }, 415],
    [{ headers: { 'Content-Encoding': 'gzip' } }, 415],
    [{ body: '' }, 400],
    [{ body: OFFER.replace('v=0', 'v=1') }, 400],
    [{ body: OFFER.replace('o=- 0 0 IN IP4 127.0.0.1\r\n', '') }, 400],
    [{ body: OFFER.replace('t=0 0\r\n', '') }, 400],
    [{ body: OFFER.replace('m=audio', 'm=video') }, 400],
    [{ body: OFFER.replace('m=application', 'm=video') }, 400],
    [{ body: Buffer.concat([Buffer.from(OFFER), Buffer.from([0xff])]) }, 400],
    [{ body: OFFER + '\u0000' }, 400],
  ];
  for (const [options, status] of invalid) {
    const result = await call(server, options);
    assert.equal(result.status, status, JSON.stringify(options));
    assert.equal(result.body.length, 0);
  }
  assert.equal(calls, 0);
});

test('encodes the configured model in the only accepted query', async (t) => {
  const server = await launch(t, { model: 'gpt-realtime:test', fetchImpl: async () => sdpResponse() });
  assert.equal((await call(server, { path: '/call?model=gpt-realtime%3Atest' })).status, 200);
  assert.equal((await call(server, { path: '/call?model=gpt-realtime:test' })).status, 404);
});

test('bounds fixed and chunked request bodies and accepts exactly 256 KiB', async (t) => {
  const sizes = [];
  const server = await launch(t, { fetchImpl: async (_url, options) => {
    sizes.push(options.body.length);
    return sdpResponse();
  } });
  const exact = OFFER + 'a=' + 'x'.repeat(LIMIT - Buffer.byteLength(OFFER) - 4) + '\r\n';
  assert.equal(Buffer.byteLength(exact), LIMIT);
  assert.equal((await call(server, { body: exact })).status, 200);
  assert.equal((await call(server, { body: exact + 'x' })).status, 413);
  assert.equal((await call(server, { body: exact + 'x', headers: { 'Transfer-Encoding': 'chunked' } })).status, 413);
  assert.equal(sizes.length, 1);
});

test('relays upstream error statuses without bodies, headers or exception details', async (t) => {
  const statuses = [400, 401, 403, 404, 429, 500, 503, 302];
  const reports = [];
  const server = await launch(t, {
    fetchImpl: async () => new Response(`private ${API_KEY} ${TOKEN}`, {
      status: statuses[reports.length], headers: { 'x-private': API_KEY, location: 'https://example.com/' },
    }),
    report: (...args) => reports.push(args),
  });
  for (const status of statuses) {
    const result = await call(server);
    assert.equal(result.status, status === 302 ? 502 : status);
    assert.equal(result.body.length, 0);
    assert.equal(result.headers['x-private'], undefined);
    assert.equal(result.headers.location, undefined);
    assert.equal(JSON.stringify(result).includes(API_KEY), false);
    assert.equal(JSON.stringify(result).includes(TOKEN), false);
  }
  assert.deepEqual(reports, statuses.map((status) => [status]));
});

test('does not follow upstream redirects on a real local fetch', async (t) => {
  let followed = false;
  const upstream = createHttpServer((req, res) => {
    req.resume();
    req.once('end', () => {
      if (req.url === '/redirect') {
        res.writeHead(302, { Location: '/followed' });
        res.end(`private ${API_KEY}`);
      } else {
        followed = true;
        res.end();
      }
    });
  });
  await new Promise((resolve, reject) => {
    upstream.once('error', reject);
    upstream.listen(0, '127.0.0.1', resolve);
  });
  t.after(() => new Promise((resolve, reject) => upstream.close((error) => error ? reject(error) : resolve())));
  const reports = [];
  const server = await launch(t, {
    fetchImpl: (_url, options) => fetch(`http://127.0.0.1:${upstream.address().port}/redirect`, options),
    report: (status) => reports.push(status),
  });
  const result = await call(server);
  assert.equal(result.status, 502);
  assert.equal(result.body.length, 0);
  assert.equal(followed, false);
  assert.deepEqual(reports, [302]);
});

test('relays a validated 201 text/plain calls answer as application/sdp', async (t) => {
  const server = await launch(t, {
    fetchImpl: async () => new Response(ANSWER, {
      status: 201,
      headers: { 'Content-Type': 'text/plain; charset=utf-8', Location: '/v1/realtime/calls/private-id' },
    }),
  });
  const result = await call(server);
  assert.equal(result.status, 200);
  assert.equal(result.headers['content-type'], 'application/sdp');
  assert.equal(result.headers.location, undefined);
  assert.equal(result.body.toString(), ANSWER);
});

test('rejects bad, oversized or sensitive upstream answers without exposing them', async (t) => {
  let canceled = false;
  const tooLarge = new ReadableStream({
    start(controller) { controller.enqueue(new Uint8Array(LIMIT + 1)); },
    cancel() { canceled = true; },
  });
  const responses = [
    () => new Response(ANSWER, { headers: { 'Content-Type': 'text/html' } }),
    () => new Response('not an answer', { headers: { 'Content-Type': 'text/plain' } }),
    () => new Response(ANSWER + `a=private:${API_KEY}\r\n`, { headers: { 'Content-Type': 'text/plain' } }),
    () => sdpResponse('not sdp'),
    () => sdpResponse(ANSWER.replace('t=0 0\r\n', '')),
    () => sdpResponse(OFFER.replace('m=application', 'm=video')),
    () => sdpResponse(Buffer.concat([Buffer.from(ANSWER), Buffer.from([0xff])])),
    () => sdpResponse(ANSWER + `a=private:${API_KEY}\r\n`),
    () => sdpResponse(ANSWER + `a=private:${TOKEN}\r\n`),
    () => sdpResponse(tooLarge),
    () => sdpResponse(ANSWER, { headers: { 'Content-Length': String(LIMIT + 1) } }),
  ];
  const reports = [];
  const server = await launch(t, { fetchImpl: async () => responses.shift()(), report: (status) => reports.push(status) });
  const numberOfCases = responses.length;
  for (let i = 0; i < numberOfCases; i++) {
    const result = await call(server);
    assert.equal(result.status, 502);
    assert.equal(result.body.length, 0);
    assert.equal(JSON.stringify(result).includes(API_KEY), false);
    assert.equal(JSON.stringify(result).includes(TOKEN), false);
  }
  assert.equal(canceled, true);
  assert.deepEqual(reports, Array(numberOfCases).fill(200));
});

test('accepts an SDP answer of exactly 256 KiB', async (t) => {
  const exact = ANSWER + 'a=' + 'x'.repeat(LIMIT - Buffer.byteLength(ANSWER) - 4) + '\r\n';
  const server = await launch(t, { fetchImpl: async () => sdpResponse(exact) });
  const result = await call(server);
  assert.equal(result.status, 200);
  assert.equal(result.body.length, LIMIT);
  assert.equal(result.body.toString(), exact);
});

test('treats a network failure as status 0 without exposing its error', async (t) => {
  const reports = [];
  const server = await launch(t, {
    fetchImpl: async () => { throw new Error(`private ${API_KEY}`); },
    report: (...args) => reports.push(args),
  });
  const result = await call(server);
  assert.equal(result.status, 502);
  assert.equal(result.body.length, 0);
  assert.equal(JSON.stringify(result).includes(API_KEY), false);
  assert.deepEqual(reports, [[0]]);
});

test('limits all requests for the lifetime of the helper', async (t) => {
  let calls = 0;
  const server = await launch(t, { fetchImpl: async () => { calls++; return sdpResponse(); } });
  for (let i = 0; i < 32; i++) assert.equal((await call(server, { token: 'wrong' })).status, 401);
  assert.equal((await call(server)).status, 429);
  assert.equal(calls, 0);
});

test('limits concurrent calls and releases slots afterward', { timeout: 5_000 }, async (t) => {
  const pending = [];
  let started;
  const allStarted = new Promise((resolve) => { started = resolve; });
  const server = await launch(t, { fetchImpl: () => new Promise((resolve) => {
    pending.push(resolve);
    if (pending.length === 4) started();
  }) });
  t.after(() => pending.forEach((resolve) => resolve(sdpResponse())));
  const requests = Array.from({ length: 4 }, () => call(server));
  await allStarted;
  assert.equal((await call(server)).status, 503);
  pending.forEach((resolve) => resolve(sdpResponse()));
  assert.deepEqual((await Promise.all(requests)).map((result) => result.status), [200, 200, 200, 200]);
  const next = call(server);
  while (pending.length < 5) await new Promise((resolve) => setImmediate(resolve));
  pending[4](sdpResponse());
  assert.equal((await next).status, 200);
});

test('aborts an upstream call when the client disconnects', { timeout: 5_000 }, async (t) => {
  let started;
  let aborted;
  let reported;
  const startedPromise = new Promise((resolve) => { started = resolve; });
  const abortedPromise = new Promise((resolve) => { aborted = resolve; });
  const reportedPromise = new Promise((resolve) => { reported = resolve; });
  const reports = [];
  const server = await launch(t, {
    fetchImpl: (_url, { signal }) => new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => { aborted(); reject(new Error('disconnected')); }, { once: true });
      started();
    }),
    report: (status) => { reports.push(status); reported(); },
  });
  const req = httpsRequest({
    hostname: '127.0.0.1', port: server.address().port, path: `/call?model=${MODEL}`, method: 'POST', ca: tls.cert,
    headers: { 'Content-Type': 'application/sdp', Authorization: `Bearer ${TOKEN}` },
  });
  req.on('error', () => {});
  req.end(OFFER);
  await startedPromise;
  req.destroy();
  await abortedPromise;
  await reportedPromise;
  assert.deepEqual(reports, [0]);
});

test('aborts a timed-out upstream call', { timeout: 5_000 }, async (t) => {
  const originalTimeout = AbortSignal.timeout.bind(AbortSignal);
  t.mock.method(AbortSignal, 'timeout', (duration) => {
    assert.equal(duration, 20_000);
    return originalTimeout(20);
  });
  const reports = [];
  const server = await launch(t, {
    fetchImpl: (_url, { signal }) => new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error(`timeout ${API_KEY}`)), { once: true });
    }),
    report: (status) => reports.push(status),
  });
  const result = await call(server);
  assert.equal(result.status, 504);
  assert.equal(result.body.length, 0);
  assert.deepEqual(reports, [0]);
});

test('uses a verified TLS certificate and hostname', async (t) => {
  const server = await launch(t, { fetchImpl: async () => sdpResponse() });
  await assert.rejects(call(server, { ca: [] }), /self-signed certificate/);
  await assert.rejects(call(server, { servername: 'localhost' }), /does not match certificate/);
  assert.equal((await call(server)).status, 200);
});
