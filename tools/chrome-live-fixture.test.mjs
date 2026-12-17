import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { setTimeout as delay } from 'node:timers/promises';
import test from 'node:test';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

test('keyboard page preserves the original route and reports only fixed events', async () => {
  const server = spawn(process.execPath, [fileURLToPath(new URL('./chrome-live-fixture.mjs', import.meta.url)), '0'], {
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let output = '';
  let errors = '';
  server.stdout.setEncoding('utf8');
  server.stderr.setEncoding('utf8');
  server.stdout.on('data', chunk => { output += chunk; });
  server.stderr.on('data', chunk => { errors += chunk; });
  const exit = once(server, 'exit');
  try {
    for (let i = 0; i < 200 && !output.includes('Ready at '); i++) {
      if (server.exitCode !== null) throw new Error('Fixture did not start.');
      await delay(10);
    }
    const port = output.match(/Ready at http:\/\/127\.0\.0\.1:(\d+)\//)?.[1];
    assert.ok(port, 'Expected the loopback fixture to start');
    const base = 'http://127.0.0.1:' + port;
    const original = await fetch(base + '/');
    assert.equal(original.status, 200);
    const originalHtml = await original.text();
    assert.match(originalHtml, /Pick a place and a fruit/);
    assert.doesNotMatch(originalHtml, /Keyboard test/);

    const response = await fetch(base + '/keyboard');
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.match(response.headers.get('content-security-policy'), /default-src 'none'/);
    const html = await response.text();
    assert.match(html, /<input id="test-field" type="text"/);
    assert.match(html, /autocomplete="off"/);
    assert.doesNotMatch(html, /(?:src|href)=["']https?:/i);
    for (const label of ['Orchard', 'Harbor', 'Meadow', 'Lemon', 'Apple', 'Pear', 'Reset test']) {
      assert.ok(html.includes(label), label);
    }
    const script = html.match(/<script>([\s\S]*?)<\/script>/)?.[1];
    assert.ok(script);

    const listeners = () => new Map();
    function element(dataset = {}, hidden = false) {
      return {
        dataset, hidden, textContent: '', value: '', handlers: listeners(),
        addEventListener(type, handler) { this.handlers.set(type, handler); },
        fire(type, event = {}) { this.handlers.get(type)?.(event); },
      };
    }
    const nodes = {
      places: element(), fruits: element({}, true), result: element({}, true),
      'test-field': element(), 'place-name': element(), 'result-value': element(), reset: element(),
    };
    const places = ['Orchard', 'Harbor', 'Meadow'].map(place => element({ place }));
    const fruits = ['Lemon', 'Apple', 'Pear'].map(fruit => element({ fruit }));
    let tight = false;
    const document = {
      activeElement: null,
      body: { classList: { toggle(name, value) { if (name === 'tight') tight = value; } } },
      getElementById(id) { assert.ok(nodes[id], id); return nodes[id]; },
      querySelectorAll(selector) {
        if (selector === '[data-place]') return places;
        if (selector === '[data-fruit]') return fruits;
        if (selector === '[data-place], [data-fruit], #reset') return [...places, ...fruits, nodes.reset];
        throw new Error('Unexpected selector');
      },
    };
    const field = nodes['test-field'];
    field.focus = () => {
      if (document.activeElement !== field) {
        document.activeElement = field;
        field.fire('focus');
      }
    };
    field.blur = () => {
      if (document.activeElement === field) {
        document.activeElement = null;
        field.fire('blur');
      }
    };
    const viewport = element();
    viewport.height = 850;
    const window = { innerHeight: 850, visualViewport: viewport, addEventListener() {} };
    let now = 1000;
    const performance = { now: () => now };
    const posted = [];
    const clientFetch = (path, options) => {
      posted.push(options.body);
      return fetch(new URL(path, base), options);
    };
    vm.runInNewContext(script, { document, window, performance, fetch: clientFetch });
    const sample = 'do-not-send-sample-text';
    field.value = sample;
    field.focus();
    viewport.height = 420;
    viewport.fire('resize');
    assert.equal(tight, false);
    viewport.height = 290;
    viewport.fire('resize');
    assert.equal(tight, true);
    let prevented = false;
    places[0].fire('pointerdown', { cancelable: true, preventDefault() { prevented = true; } });
    assert.equal(prevented, true);
    places[0].fire('click');
    assert.equal(document.activeElement, field);
    assert.equal(nodes.places.hidden, true);
    assert.equal(nodes.fruits.hidden, false);
    assert.equal(nodes['place-name'].textContent, 'Orchard');
    field.blur();
    now += 100;
    fruits[0].fire('click');
    assert.equal(document.activeElement, field, 'Recent blur should be refocused during the button action');
    assert.equal(nodes['result-value'].textContent, 'Orchard · Lemon');
    assert.equal(nodes.result.hidden, false);
    nodes.reset.fire('click');
    assert.equal(field.value, '');
    assert.equal(nodes.places.hidden, false);
    viewport.height = 850;
    viewport.fire('resize');
    assert.equal(tight, false);
    for (let i = 0; i < 200 && posted.length < 10; i++) await delay(10);
    assert.deepEqual(posted, [
      'keyboard:opened', 'keyboard:focus', 'keyboard:viewport:reduced', 'keyboard:place:Orchard',
      'keyboard:blur', 'keyboard:fruit:Lemon', 'keyboard:complete', 'keyboard:focus',
      'keyboard:reset', 'keyboard:viewport:restored',
    ]);
    assert.ok(posted.every(event => !event.includes(sample)));
    const invalid = await fetch(base + '/events', { method: 'POST', body: sample });
    assert.equal(invalid.status, 400);
    const crossOrigin = await fetch(base + '/events', {
      method: 'POST', headers: { Origin: 'https://example.invalid' }, body: 'keyboard:focus',
    });
    assert.equal(crossOrigin.status, 403);
    const oversized = await fetch(base + '/events', { method: 'POST', body: 'x'.repeat(129) });
    assert.equal(oversized.status, 413);
    for (let i = 0; i < 200 && !output.includes('Keyboard viewport restored'); i++) await delay(10);
    assert.match(output, /Keyboard test place selected: Orchard/);
    assert.match(output, /Keyboard test fruit selected: Lemon/);
    assert.match(output, /Keyboard viewport reduced/);
    assert.match(output, /Keyboard viewport restored/);
    assert.doesNotMatch(output, new RegExp(sample));
    assert.equal(errors, '');
  } finally {
    if (server.exitCode === null) server.kill('SIGTERM');
    await exit;
  }
});
