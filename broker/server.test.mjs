import assert from 'node:assert/strict';
import { request as httpRequest } from 'node:http';
import { test } from 'node:test';
import { createBroker, issueClientSecret } from './server.mjs';

const CLIENT_TOKEN = 'test-client-token-0123456789-abcdef';
const API_KEY = 'test-server-key-must-stay-private';
const MODEL = 'gpt-realtime-2.1';
const VALID_BODY = JSON.stringify({ model: MODEL });

async function launch(t, options = {}) {
  const server = createBroker({ apiKey: API_KEY, clientToken: CLIENT_TOKEN, ...options });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve())));
  return server;
}

function call(server, { method = 'POST', path = '/token', token = CLIENT_TOKEN, body = VALID_BODY, headers = {} } = {}) {
  return new Promise((resolve, reject) => {
    const req = httpRequest({
      host: '127.0.0.1',
      port: server.address().port,
      path,
      method,
      headers: {
        'Content-Type': 'application/json',
        ...(token === null ? {} : { Authorization: `Bearer ${token}` }),
        ...headers,
      },
    }, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.on('end', () => resolve({
        status: res.statusCode,
        headers: res.headers,
        body: Buffer.concat(chunks).toString('utf8'),
      }));
      res.on('error', reject);
    });
    req.on('error', reject);
    req.end(body);
  });
}

test('standalone exchange requests a short lifetime and strips unrelated response data', async () => {
  const result = await issueClientSecret({
    apiKey: API_KEY, model: MODEL, seconds: 600,
    fetchImpl: async (url, options) => {
      assert.equal(url, 'https://api.openai.com/v1/realtime/client_secrets');
      assert.equal(options.redirect, 'error');
      assert.equal(options.headers.Authorization, `Bearer ${API_KEY}`);
      assert.deepEqual(JSON.parse(options.body), {
        expires_after: { anchor: 'created_at', seconds: 600 },
        session: { type: 'realtime', model: MODEL },
      });
      return Response.json({ value: 'ek_abc123', expires_at: 2000000000, extra: API_KEY });
    },
  });
  assert.deepEqual(result, { status: 200, secret: { value: 'ek_abc123', expires_at: 2000000000 } });
});

test('standalone exchange never returns an error body from OpenAI', async () => {
  const failure = await issueClientSecret({
    apiKey: API_KEY, model: MODEL, seconds: 600,
    fetchImpl: async () => new Response(API_KEY, { status: 401 }),
  });
  assert.deepEqual(failure, { status: 401 });
});

test('requires credentials and a bounded explicit model allowlist', () => {
  assert.throws(() => createBroker({ apiKey: '', clientToken: CLIENT_TOKEN }), /OPENAI_API_KEY/);
  assert.throws(() => createBroker({ apiKey: API_KEY, clientToken: 'short' }), /BROKER_CLIENT_TOKEN/);
  assert.throws(() => createBroker({ apiKey: CLIENT_TOKEN, clientToken: CLIENT_TOKEN }), /must differ/);
  assert.throws(() => createBroker({ apiKey: API_KEY, clientToken: CLIENT_TOKEN, allowedModels: ['*'] }), /ALLOWED_REALTIME_MODELS/);
  assert.throws(() => createBroker({ apiKey: API_KEY, clientToken: CLIENT_TOKEN, allowedModels: [] }), /ALLOWED_REALTIME_MODELS/);
});

test('forwards only the allowlisted model to the fixed OpenAI endpoint', async (t) => {
  const seen = [];
  const server = await launch(t, {
    allowedModels: [MODEL, 'gpt-realtime-test'],
    fetchImpl: async (url, options) => {
      seen.push({ url, options });
      return Response.json({ value: 'ek_ephemeral-test-value', expires_at: 2000000000, session: { hidden: API_KEY } });
    },
  });
  const result = await call(server, { body: JSON.stringify({ model: 'gpt-realtime-test' }) });

  assert.equal(result.status, 200);
  assert.equal(result.headers['cache-control'], 'no-store');
  assert.deepEqual(JSON.parse(result.body), { value: 'ek_ephemeral-test-value', expires_at: 2000000000 });
  assert.equal(result.body.includes(API_KEY), false);
  assert.equal(seen.length, 1);
  assert.equal(seen[0].url, 'https://api.openai.com/v1/realtime/client_secrets');
  assert.equal(seen[0].options.method, 'POST');
  assert.equal(seen[0].options.headers.Authorization, `Bearer ${API_KEY}`);
  assert.equal(seen[0].options.redirect, 'error');
  assert.deepEqual(JSON.parse(seen[0].options.body), {
    expires_after: { anchor: 'created_at', seconds: 60 },
    session: { type: 'realtime', model: 'gpt-realtime-test' },
  });
});

test('rejects unauthenticated, malformed, oversized and non-allowlisted requests without calling upstream', async (t) => {
  let calls = 0;
  const server = await launch(t, { fetchImpl: async () => { calls++; throw new Error('unexpected'); } });
  assert.equal((await call(server, { token: null })).status, 401);
  assert.equal((await call(server, { token: 'wrong-token' })).status, 401);
  assert.equal((await call(server, { method: 'GET' })).status, 405);
  assert.equal((await call(server, { path: '/other' })).status, 404);
  assert.equal((await call(server, { headers: { 'Content-Type': 'text/plain' } })).status, 415);
  assert.equal((await call(server, { body: '{' })).status, 400);
  assert.equal((await call(server, { body: JSON.stringify({ model: 'other-model' }) })).status, 400);
  assert.equal((await call(server, { body: JSON.stringify({ model: MODEL, url: 'https://example.com' }) })).status, 400);
  assert.equal((await call(server, { body: JSON.stringify([MODEL]) })).status, 400);
  assert.equal((await call(server, { body: 'x'.repeat(5000) })).status, 413);
  assert.equal((await call(server, { body: 'x'.repeat(5000), headers: { 'Transfer-Encoding': 'chunked' } })).status, 413);
  assert.equal(calls, 0);
});

test('does not expose upstream errors, credentials, malformed data or oversized responses', async (t) => {
  const responses = [
    () => new Response(`upstream error containing ${API_KEY}`, { status: 500 }),
    () => new Response('not json'),
    () => Response.json({ value: 'secret-only' }),
    () => Response.json({ value: 'not-a-client-secret', expires_at: 2000000000 }),
    () => Response.json({ value: 'ek_' + API_KEY, expires_at: 2000000000 }),
    () => Response.json({ value: 'secret', expires_at: -1 }),
    () => Response.json({ value: API_KEY, expires_at: 2000000000 }),
    () => Response.json({ value: CLIENT_TOKEN, expires_at: 2000000000 }),
    () => new Response('x'.repeat(70_000)),
    () => { throw new Error(`connection failed with ${API_KEY}`); },
  ];
  const server = await launch(t, { fetchImpl: async () => responses.shift()() });
  for (let i = 0; i < 8; i++) {
    const result = await call(server);
    assert.equal(result.status, 502);
    assert.equal(result.headers['cache-control'], 'no-store');
    assert.deepEqual(JSON.parse(result.body), { error: 'Token service unavailable' });
    assert.equal(result.body.includes(API_KEY), false);
  }
});

test('limits total requests including failed authentication', async (t) => {
  let calls = 0;
  const server = await launch(t, { fetchImpl: async () => { calls++; return Response.json({}); } });
  for (let i = 0; i < 30; i++) assert.equal((await call(server, { token: 'wrong' })).status, 401);
  const limited = await call(server);
  assert.equal(limited.status, 429);
  assert.equal(limited.headers['retry-after'], '60');
  assert.equal(calls, 0);
});

test('caps concurrent upstream calls and recovers when they finish', async (t) => {
  const pending = [];
  let allStarted;
  const started = new Promise((resolve) => { allStarted = resolve; });
  const server = await launch(t, {
    fetchImpl: () => new Promise((resolve) => {
      pending.push(resolve);
      if (pending.length === 4) allStarted();
    }),
  });
  t.after(() => pending.forEach((resolve) => resolve(Response.json({ value: 'ek_done', expires_at: 2000000000 }))));
  const requests = Array.from({ length: 4 }, () => call(server));
  await started;
  assert.equal((await call(server)).status, 503);
  pending.forEach((resolve) => resolve(Response.json({ value: 'ek_done', expires_at: 2000000000 })));
  assert.deepEqual((await Promise.all(requests)).map((result) => result.status), [200, 200, 200, 200]);
  assert.equal(pending.length, 4);
});

test('cancels the upstream call if the client disconnects', { timeout: 5_000 }, async (t) => {
  let started;
  let aborted;
  const startedPromise = new Promise((resolve) => { started = resolve; });
  const abortedPromise = new Promise((resolve) => { aborted = resolve; });
  const server = await launch(t, {
    fetchImpl: (_url, { signal }) => new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => {
        aborted();
        reject(new Error('aborted'));
      }, { once: true });
      started();
    }),
  });
  const req = httpRequest({
    host: '127.0.0.1', port: server.address().port, path: '/token', method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${CLIENT_TOKEN}` },
  });
  req.on('error', () => {});
  req.end(VALID_BODY);
  await startedPromise;
  req.destroy();
  await abortedPromise;
});

test('times out an unresponsive upstream without exposing its error', { timeout: 15_000 }, async (t) => {
  const server = await launch(t, {
    fetchImpl: (_url, { signal }) => new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error(`timeout contained ${API_KEY}`)), { once: true });
    }),
  });
  const result = await call(server);
  assert.equal(result.status, 504);
  assert.deepEqual(JSON.parse(result.body), { error: 'Token service unavailable' });
  assert.equal(result.body.includes(API_KEY), false);
});
