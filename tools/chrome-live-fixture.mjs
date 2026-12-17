#!/usr/bin/env node
// Run `node tools/chrome-live-fixture.mjs [port]`, then use adb reverse to
// forward the same port to this loopback-only server. Port 0 chooses a free port.
// Open /keyboard for the compact version with a real, focusable test field.
import http from 'node:http';

const input = process.argv[2] ?? '8765';
if (process.argv.length > 3 || !/^\d{1,5}$/.test(input) || Number(input) > 65535) {
  console.error('Usage: node tools/chrome-live-fixture.mjs [port from 0 to 65535]');
  process.exit(2);
}

const events = new Map([
  ['page:opened', 'Page opened'],
  ['place:Orchard', 'Place selected: Orchard'],
  ['place:Harbor', 'Place selected: Harbor'],
  ['place:Meadow', 'Place selected: Meadow'],
  ['fruit:Lemon', 'Fruit selected: Lemon'],
  ['fruit:Apple', 'Fruit selected: Apple'],
  ['fruit:Pear', 'Fruit selected: Pear'],
  ['flow:complete', 'Result shown'],
  ['flow:reset', 'Test reset'],
  ['keyboard:opened', 'Keyboard test page opened'],
  ['keyboard:focus', 'Test field focused'],
  ['keyboard:blur', 'Test field blurred'],
  ['keyboard:viewport:reduced', 'Keyboard viewport reduced'],
  ['keyboard:viewport:restored', 'Keyboard viewport restored'],
  ['keyboard:place:Orchard', 'Keyboard test place selected: Orchard'],
  ['keyboard:place:Harbor', 'Keyboard test place selected: Harbor'],
  ['keyboard:place:Meadow', 'Keyboard test place selected: Meadow'],
  ['keyboard:fruit:Lemon', 'Keyboard test fruit selected: Lemon'],
  ['keyboard:fruit:Apple', 'Keyboard test fruit selected: Apple'],
  ['keyboard:fruit:Pear', 'Keyboard test fruit selected: Pear'],
  ['keyboard:complete', 'Keyboard test result shown'],
  ['keyboard:reset', 'Keyboard test reset'],
]);

const page = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="color-scheme" content="light">
  <title>AndroidFly local test</title>
  <style>
    :root { color-scheme: light; font-family: system-ui, -apple-system, sans-serif; color: #17332c; background: #f5f7f1; }
    * { box-sizing: border-box; }
    [hidden] { display: none !important; }
    body { margin: 0; padding: clamp(112px, 16vh, 138px) 18px 32px; }
    main { max-width: 480px; margin: 0 auto; }
    .brand { color: #527468; font-size: 12px; font-weight: 750; letter-spacing: .11em; text-transform: uppercase; }
    h1 { margin: 9px 0 4px; font-size: clamp(26px, 7vw, 32px); line-height: 1.12; letter-spacing: -.04em; }
    .intro { margin: 0 0 20px; color: #577068; font-size: 15px; line-height: 1.45; }
    .card { padding: 19px; border: 1px solid #dce8dc; border-radius: 24px; background: #fff; box-shadow: 0 14px 34px #1c4b2710; }
    .step { margin: 0 0 7px; color: #367256; font-size: 12px; font-weight: 750; letter-spacing: .08em; text-transform: uppercase; }
    h2 { margin: 0; font-size: 22px; letter-spacing: -.03em; }
    .hint { margin: 5px 0 15px; color: #61786f; font-size: 14px; line-height: 1.4; }
    .choices { display: grid; gap: 9px; }
    button { display: flex; align-items: center; width: 100%; min-height: 57px; padding: 10px 15px; border: 1px solid #dbe8dd; border-radius: 15px; background: #f8fbf7; color: #173d2f; text-align: left; font: inherit; font-size: 17px; font-weight: 650; cursor: pointer; }
    button:focus-visible { outline: 3px solid #287c55; outline-offset: 3px; }
    button:active { background: #e3f4e8; }
    .dot { width: 11px; height: 11px; margin-right: 13px; border-radius: 50%; background: #75b77f; }
    .arrow { margin-left: auto; color: #769589; font-size: 20px; font-weight: 400; }
    .summary { margin: 15px 0 18px; padding: 17px; border-radius: 16px; background: #e9f5e7; color: #1a5b38; font-size: 22px; font-weight: 750; overflow-wrap: anywhere; }
    .reset { justify-content: center; border-color: #276b49; background: #276b49; color: white; }
    .reset:active { background: #1d5037; }
    footer { margin-top: 15px; color: #6c8179; font-size: 12px; line-height: 1.45; text-align: center; }
  </style>
</head>
<body>
  <main>
    <header>
      <div class="brand">AndroidFly · Local test</div>
      <h1>Pick a place and a fruit</h1>
      <p class="intro">A simple two-step task in this tab.</p>
    </header>
    <section class="card" id="places" aria-labelledby="places-title">
      <p class="step">Step 1 of 2</p>
      <h2 id="places-title">Choose a place</h2>
      <p class="hint">Select one option to continue.</p>
      <div class="choices">
        <button type="button" data-place="Orchard"><span class="dot" aria-hidden="true"></span><span>Orchard</span><span class="arrow" aria-hidden="true">›</span></button>
        <button type="button" data-place="Harbor"><span class="dot" aria-hidden="true"></span><span>Harbor</span><span class="arrow" aria-hidden="true">›</span></button>
        <button type="button" data-place="Meadow"><span class="dot" aria-hidden="true"></span><span>Meadow</span><span class="arrow" aria-hidden="true">›</span></button>
      </div>
    </section>
    <section class="card" id="fruits" aria-labelledby="fruits-title" hidden>
      <p class="step">Step 2 of 2</p>
      <h2 id="fruits-title">Choose a fruit</h2>
      <p class="hint">Your place is <strong id="place-name"></strong>.</p>
      <div class="choices">
        <button type="button" data-fruit="Lemon"><span class="dot" aria-hidden="true"></span><span>Lemon</span><span class="arrow" aria-hidden="true">›</span></button>
        <button type="button" data-fruit="Apple"><span class="dot" aria-hidden="true"></span><span>Apple</span><span class="arrow" aria-hidden="true">›</span></button>
        <button type="button" data-fruit="Pear"><span class="dot" aria-hidden="true"></span><span>Pear</span><span class="arrow" aria-hidden="true">›</span></button>
      </div>
    </section>
    <section class="card" id="result" aria-labelledby="result-title" hidden>
      <p class="step">Complete</p>
      <h2 id="result-title">Selection complete</h2>
      <p class="hint">Your choices are ready.</p>
      <div class="summary" id="result-value" role="status" aria-live="polite"></div>
      <button class="reset" type="button" id="reset">Reset test</button>
    </section>
    <footer>Local test page · No account or personal information needed</footer>
  </main>
  <script>
    const allowedPlaces = new Set(['Orchard', 'Harbor', 'Meadow']);
    const allowedFruits = new Set(['Lemon', 'Apple', 'Pear']);
    const sections = { places: document.getElementById('places'), fruits: document.getElementById('fruits'), result: document.getElementById('result') };
    const placeName = document.getElementById('place-name');
    const resultValue = document.getElementById('result-value');
    let place = null;
    let eventQueue = Promise.resolve();
    function report(event) {
      eventQueue = eventQueue.then(() => fetch('/events', {
        method: 'POST', headers: { 'Content-Type': 'text/plain;charset=UTF-8' }, body: event, cache: 'no-store', keepalive: true,
      })).catch(() => {});
    }
    function show(name) {
      for (const [key, section] of Object.entries(sections)) section.hidden = key !== name;
    }
    for (const button of document.querySelectorAll('[data-place]')) {
      button.addEventListener('click', () => {
        const selection = button.dataset.place;
        if (!allowedPlaces.has(selection)) return;
        place = selection;
        placeName.textContent = selection;
        report('place:' + selection);
        show('fruits');
      });
    }
    for (const button of document.querySelectorAll('[data-fruit]')) {
      button.addEventListener('click', () => {
        const selection = button.dataset.fruit;
        if (!place || !allowedFruits.has(selection)) return;
        resultValue.textContent = place + ' · ' + selection;
        report('fruit:' + selection);
        report('flow:complete');
        show('result');
      });
    }
    document.getElementById('reset').addEventListener('click', () => {
      place = null;
      placeName.textContent = '';
      resultValue.textContent = '';
      report('flow:reset');
      show('places');
    });
    report('page:opened');
  </script>
</body>
</html>`;

// This page keeps the input in place while the options change. The 92px space
// above it is reserved for the AndroidFly toolbar, including with the IME open.
const keyboardPage = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1, interactive-widget=resizes-visual">
  <meta name="color-scheme" content="light">
  <title>AndroidFly keyboard test</title>
  <style>
    :root { color-scheme: light; font-family: system-ui, -apple-system, sans-serif; background: #f5f7f1; color: #17332c; }
    * { box-sizing: border-box; }
    [hidden] { display: none !important; }
    body { margin: 0; padding: 92px 14px 14px; }
    main { max-width: 480px; margin: 0 auto; }
    header { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; margin-bottom: 7px; }
    h1 { margin: 0; font-size: 20px; line-height: 1.15; letter-spacing: -.035em; }
    .badge { color: #4c7562; font-size: 11px; font-weight: 750; letter-spacing: .08em; text-transform: uppercase; white-space: nowrap; }
    label { display: block; margin-bottom: 4px; color: #355e4b; font-size: 13px; font-weight: 700; }
    input { display: block; width: 100%; height: 43px; padding: 0 12px; border: 1px solid #9cbaa5; border-radius: 12px; background: #fff; color: #17332c; font: inherit; font-size: 16px; }
    input::placeholder { color: #6c8377; }
    input:focus-visible, button:focus-visible { outline: 3px solid #2c8058; outline-offset: 2px; }
    .card { margin-top: 10px; padding: 12px; border: 1px solid #dce8dc; border-radius: 17px; background: #fff; box-shadow: 0 9px 23px #1c4b2710; }
    .step { margin: 0 0 3px; color: #39785a; font-size: 11px; font-weight: 750; letter-spacing: .07em; text-transform: uppercase; }
    h2 { margin: 0 0 9px; font-size: 18px; line-height: 1.2; letter-spacing: -.025em; }
    .choices { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 6px; }
    button { min-height: 52px; padding: 6px; border: 1px solid #cfdfd0; border-radius: 12px; background: #edf7ed; color: #1c5537; font: inherit; font-size: clamp(13px, 3.8vw, 16px); font-weight: 700; white-space: nowrap; cursor: pointer; }
    button:active { background: #d8eedb; }
    .summary { margin: 2px 0 8px; color: #1c6340; font-size: 19px; font-weight: 750; }
    .reset { width: 100%; min-height: 46px; background: #276b49; border-color: #276b49; color: white; }
    body.tight { padding: 88px 12px 8px; }
    .tight header { margin-bottom: 4px; }
    .tight h1 { font-size: 18px; }
    .tight label { margin-bottom: 2px; font-size: 12px; }
    .tight input { height: 38px; }
    .tight .card { margin-top: 6px; padding: 7px; }
    .tight .step { margin-bottom: 2px; font-size: 10px; }
    .tight h2 { margin-bottom: 5px; font-size: 16px; }
    .tight button { min-height: 48px; }
    .tight .summary { margin: 0 0 5px; font-size: 17px; }
    .tight .reset { min-height: 44px; }
  </style>
</head>
<body>
  <main>
    <header><h1>Keyboard test</h1><span class="badge">Local only</span></header>
    <label for="test-field">Test field · sample text only</label>
    <input id="test-field" type="text" inputmode="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" maxlength="128" placeholder="Tap to open the keyboard">
    <section class="card" id="places" aria-labelledby="places-title">
      <p class="step">Step 1 of 2</p>
      <h2 id="places-title">Choose a place</h2>
      <div class="choices">
        <button type="button" data-place="Orchard">Orchard</button>
        <button type="button" data-place="Harbor">Harbor</button>
        <button type="button" data-place="Meadow">Meadow</button>
      </div>
    </section>
    <section class="card" id="fruits" aria-labelledby="fruits-title" hidden>
      <p class="step">Step 2 of 2 · <span id="place-name"></span></p>
      <h2 id="fruits-title">Choose a fruit</h2>
      <div class="choices">
        <button type="button" data-fruit="Lemon">Lemon</button>
        <button type="button" data-fruit="Apple">Apple</button>
        <button type="button" data-fruit="Pear">Pear</button>
      </div>
    </section>
    <section class="card" id="result" aria-labelledby="result-title" hidden>
      <p class="step">Complete</p>
      <h2 id="result-title">Selection complete</h2>
      <div class="summary" id="result-value" role="status" aria-live="polite"></div>
      <button class="reset" type="button" id="reset">Reset test</button>
    </section>
  </main>
  <script>
    const allowedPlaces = new Set(['Orchard', 'Harbor', 'Meadow']);
    const allowedFruits = new Set(['Lemon', 'Apple', 'Pear']);
    const sections = { places: document.getElementById('places'), fruits: document.getElementById('fruits'), result: document.getElementById('result') };
    const field = document.getElementById('test-field');
    const placeName = document.getElementById('place-name');
    const resultValue = document.getElementById('result-value');
    let place = null;
    let eventQueue = Promise.resolve();
    let lastBlur = -Infinity;
    function report(event) {
      eventQueue = eventQueue.then(() => fetch('/events', {
        method: 'POST', headers: { 'Content-Type': 'text/plain;charset=UTF-8' }, body: event, cache: 'no-store', keepalive: true,
      })).catch(() => {});
    }
    function show(name) {
      for (const [key, section] of Object.entries(sections)) section.hidden = key !== name;
    }
    field.addEventListener('focus', () => report('keyboard:focus'));
    field.addEventListener('blur', () => { lastBlur = performance.now(); report('keyboard:blur'); });
    function preserveFocus(event) {
      if (document.activeElement === field && event.cancelable) event.preventDefault();
    }
    function restoreRecentFocus() {
      if (document.activeElement !== field && performance.now() - lastBlur < 750) field.focus({ preventScroll: true });
    }
    const buttons = document.querySelectorAll('[data-place], [data-fruit], #reset');
    for (const button of buttons) {
      button.addEventListener('pointerdown', preserveFocus);
      button.addEventListener('mousedown', preserveFocus);
    }
    for (const button of document.querySelectorAll('[data-place]')) {
      button.addEventListener('click', () => {
        const selection = button.dataset.place;
        if (!allowedPlaces.has(selection)) return;
        place = selection;
        placeName.textContent = selection;
        report('keyboard:place:' + selection);
        show('fruits');
        restoreRecentFocus();
      });
    }
    for (const button of document.querySelectorAll('[data-fruit]')) {
      button.addEventListener('click', () => {
        const selection = button.dataset.fruit;
        if (!place || !allowedFruits.has(selection)) return;
        resultValue.textContent = place + ' · ' + selection;
        report('keyboard:fruit:' + selection);
        report('keyboard:complete');
        show('result');
        restoreRecentFocus();
      });
    }
    document.getElementById('reset').addEventListener('click', () => {
      place = null;
      field.value = '';
      placeName.textContent = '';
      resultValue.textContent = '';
      report('keyboard:reset');
      show('places');
      restoreRecentFocus();
    });
    const viewport = window.visualViewport;
    let fullHeight = Math.max(window.innerHeight, viewport?.height || 0);
    let viewportReduced = false;
    function updateViewport() {
      const height = viewport?.height || window.innerHeight;
      fullHeight = Math.max(fullHeight, height);
      document.body.classList.toggle('tight', height < 340);
      const reduced = fullHeight - height > 80;
      if (reduced !== viewportReduced) {
        viewportReduced = reduced;
        report(reduced ? 'keyboard:viewport:reduced' : 'keyboard:viewport:restored');
      }
    }
    viewport?.addEventListener('resize', updateViewport);
    window.addEventListener('resize', updateViewport);
    report('keyboard:opened');
    updateViewport();
  </script>
</body>
</html>`;

const server = http.createServer((request, response) => {
  response.setHeader('Cache-Control', 'no-store');
  response.setHeader('X-Content-Type-Options', 'nosniff');
  response.setHeader('Referrer-Policy', 'same-origin');
  if (request.method === 'GET' && (request.url === '/' || request.url === '/keyboard')) {
    response.setHeader('Content-Type', 'text/html; charset=utf-8');
    response.setHeader('Content-Security-Policy', "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
    response.end(request.url === '/keyboard' ? keyboardPage : page);
    return;
  }
  if (request.method === 'POST' && request.url === '/events') {
    const origin = request.headers.origin;
    if (origin && origin !== 'http://' + request.headers.host) {
      response.writeHead(403).end();
      request.resume();
      return;
    }
    let body = '';
    let rejected = false;
    request.setEncoding('utf8');
    request.on('error', () => {});
    request.on('data', chunk => {
      if (rejected) return;
      if (body.length + chunk.length > 128) {
        rejected = true;
        response.writeHead(413).end();
      } else body += chunk;
    });
    request.on('end', () => {
      if (rejected) return;
      const event = events.get(body);
      if (!event) {
        response.writeHead(400).end();
        return;
      }
      console.log(new Date().toISOString(), event);
      response.writeHead(204).end();
    });
    return;
  }
  response.writeHead(404).end();
});

server.on('error', () => {
  console.error('Could not start the local test server. Check the port and try again.');
  process.exitCode = 1;
});
server.listen(Number(input), '127.0.0.1', () => {
  console.log(new Date().toISOString(), 'Ready at http://127.0.0.1:' + server.address().port + '/');
});
