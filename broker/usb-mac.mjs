#!/usr/bin/env node
// Local launcher for a single authorized AndroidFly device. No key material is logged.
import { spawnSync } from 'node:child_process';
import { createHash, randomBytes, X509Certificate } from 'node:crypto';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { createUsbServer } from './usb-server.mjs';
import { promptForKey } from './mac-key.mjs';

const [serial, option, ...extra] = process.argv.slice(2);
const checkOnly = option === '--check';
const model = process.env.ANDROIDFLY_REALTIME_MODEL || 'gpt-realtime-2.1';
if (!/^[A-Za-z0-9_.:-]{1,128}$/.test(serial ?? '') || extra.length || (option && !checkOnly)) {
  console.error('Usage: node --use-env-proxy broker/usb-mac.mjs DEVICE_SERIAL [--check]');
  process.exit(2);
}
if (!/^[A-Za-z0-9._:-]{1,128}$/.test(model)) {
  console.error('Invalid ANDROIDFLY_REALTIME_MODEL.');
  process.exit(2);
}

// Never forward an inherited project key to adb, OpenSSL or the dialog process.
const initialKey = process.env.OPENAI_API_KEY;
delete process.env.OPENAI_API_KEY;
function adb(args, input) {
  const child = spawnSync('adb', ['-s', serial, ...args], {
    encoding: 'utf8', timeout: 12_000, input, stdio: ['pipe', 'pipe', 'pipe'],
  });
  return child.status === 0 ? child.stdout.trim() : null;
}

function temporaryIdentity() {
  const child = spawnSync('openssl', [
    'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256',
    '-nodes', '-keyout', '-', '-out', '-', '-days', '1', '-subj', '/CN=AndroidFly USB',
    '-addext', 'subjectAltName=IP:127.0.0.1',
  ], { encoding: 'utf8', timeout: 10_000, stdio: ['ignore', 'pipe', 'pipe'] });
  const key = child.stdout?.match(/-----BEGIN PRIVATE KEY-----[\s\S]*?-----END PRIVATE KEY-----/)?.[0];
  const cert = child.stdout?.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/)?.[0];
  if (child.status !== 0 || !key || !cert) {
    console.error('Unable to create a temporary certificate. Use OpenSSL 3 on your PATH.');
    process.exit(1);
  }
  return { key, cert };
}

if (adb(['get-state']) !== 'device') {
  console.error('Connect the selected phone and approve USB debugging first.');
  process.exit(1);
}
const tls = temporaryIdentity();
const token = randomBytes(32).toString('hex');
const fingerprint = createHash('sha256').update(new X509Certificate(tls.cert).raw).digest('hex');
const apiKey = checkOnly ? 'sk-offline-check-never-sent' : (initialKey?.trim() || promptForKey());
if (!/^sk-[\x21-\x7e]{16,4090}$/.test(apiKey ?? '')) {
  console.error('No valid project key supplied. Nothing was sent to OpenAI.');
  process.exit(1);
}

const server = createUsbServer({
  apiKey, token, tls, model,
  // The check is a deliberate local rejection. It can never report a live session.
  ...(checkOnly ? { fetchImpl: async () => new Response(null, { status: 503 }) } : {}),
  report(status) {
    if (checkOnly) console.log('USB CHECK OK — authenticated SDP arrived. Offline test returned HTTP 503.');
    else if (status) console.log('OpenAI calls endpoint returned HTTP %d.', status);
    else console.error('OpenAI call could not be reached from the Mac.');
  },
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');
const port = server.address().port;
const target = 'tcp:' + port;
// Matching ports preserve the expected HTTP Host value through the ADB mapping.
if (adb(['reverse', '--no-rebind', target, target]) === null) {
  console.error('Could not reserve a USB port. Check the selected device and ADB version.');
  server.close();
  process.exit(1);
}
let stopping = false;
function stop() {
  if (stopping) return;
  stopping = true;
  server.close();
  server.closeAllConnections();
  const mappings = adb(['reverse', '--list']);
  if (mappings?.split('\n').some(line => line.trim().endsWith(' ' + target + ' ' + target))) {
    adb(['reverse', '--remove', target]);
  }
  console.log('AndroidFly USB helper stopped.');
  process.exit(0);
}
process.once('SIGINT', stop);
process.once('SIGTERM', stop);
process.once('SIGHUP', stop);
setTimeout(stop, (checkOnly ? 3 : 15) * 60_000);

function pair() {
  // stdin keeps the temporary pairing out of host command arguments and terminal history.
  const script = 'IFS= read -r pair && am broadcast --user current -a dev.androidfly.PAIR_USB -p dev.androidfly --es code "$pair"';
  const reply = adb(['shell', '-T', script], `af1_${port}_${fingerprint}_${token}\n`);
  if (reply?.includes('Broadcast completed: result=42')) {
    console.log('Pairing accepted by AndroidFly. Tap Test connection on the phone.');
  } else {
    console.log('Open AndroidFly → OpenAI Realtime → USB Mac, then enter pair here.');
  }
}
console.log(checkOnly ? 'Offline check only. No OpenAI calls.' : `USB setup ready for ${model}, limited to 15 minutes.`);
pair();
const commands = createInterface({ input: process.stdin });
commands.on('line', line => {
  if (line.trim() === 'pair') pair();
  if (line.trim() === 'stop') stop();
});
commands.on('SIGINT', stop);
