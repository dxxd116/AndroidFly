#!/usr/bin/env node
// For the direct OpenAI profile in AndroidFly 0.1.1 and later.
import { spawnSync } from 'node:child_process';
import { promptForKey } from './mac-key.mjs';
import { issueClientSecret } from './server.mjs';

if (process.platform !== 'darwin' || process.argv.length !== 2) {
  console.error('Run node --use-env-proxy broker/client-secret.mjs on macOS without command arguments.');
  process.exit(2);
}
const model = process.env.ANDROIDFLY_REALTIME_MODEL || 'gpt-realtime-2.1';
if (!/^[A-Za-z0-9._:-]{1,128}$/.test(model)) {
  console.error('Invalid ANDROIDFLY_REALTIME_MODEL.');
  process.exit(2);
}
const inheritedKey = process.env.OPENAI_API_KEY?.trim();
delete process.env.OPENAI_API_KEY;
const apiKey = inheritedKey || promptForKey();
if (!/^sk-[\x21-\x7e]{16,4090}$/.test(apiKey ?? '')) {
  console.error('No valid project key supplied. Nothing was sent to OpenAI.');
  process.exit(1);
}
const response = await issueClientSecret({
  apiKey, model, seconds: 600, signal: AbortSignal.timeout(15_000),
}).catch(() => null);
if (!response) {
  console.error('Unable to reach OpenAI or read its response. Check the Mac connection.');
  process.exit(1);
}
const { secret, status } = response;
if (!secret || secret.expires_at <= Date.now() / 1000) {
  console.error('OpenAI did not issue a usable client secret (HTTP %d). Check project access, model and API credits.', status);
  process.exit(1);
}

// The dialog reads its input through a pipe. Neither secret enters argv, a file or the console.
// A user can select and copy the temporary value. The helper never changes the clipboard.
const dialog = `ObjC.import('Foundation')
const input = $.NSFileHandle.fileHandleWithStandardInput.readDataToEndOfFile
const data = JSON.parse(ObjC.unwrap($.NSString.alloc.initWithDataEncoding(input, $.NSUTF8StringEncoding)))
const app = Application.currentApplication()
app.includeStandardAdditions = true
app.activate()
const expires = new Date(data.expiry * 1000).toLocaleTimeString()
app.displayDialog('Use this temporary secret in AndroidFly → OpenAI Realtime → Client secret. Model ' + data.model +
    '. Valid for new connections until ' + expires + '. Keep it private.', {
  withTitle: 'AndroidFly · Temporary client secret',
  defaultAnswer: data.value, buttons: ['Done'], defaultButton: 'Done',
  givingUpAfter: Math.max(1, Math.min(600, Math.floor(data.expiry - Date.now() / 1000)))
})
void 0`;
const child = spawnSync('/usr/bin/osascript', ['-l', 'JavaScript', '-e', dialog], {
  input: JSON.stringify({ model, value: secret.value, expiry: secret.expires_at }),
  stdio: ['pipe', 'ignore', 'ignore'], timeout: 610_000,
});
if (child.status !== 0) {
  console.error('The private macOS dialog could not be displayed. The issued secret will expire automatically.');
  process.exit(1);
}
