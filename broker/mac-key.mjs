import { spawnSync } from 'node:child_process';

// The masked dialog returns its value to this process through an anonymous pipe.
export function promptForKey() {
  if (process.platform !== 'darwin') return null;
  const script = `set response to display dialog "Enter your OpenAI project API key (sk-…). The key stays in memory on this Mac. Realtime API charges may apply. Only enter a key for your own project." with title "AndroidFly · OpenAI Realtime" default answer "" with hidden answer buttons {"Cancel","Connect"} default button "Connect" cancel button "Cancel" giving up after 600
if gave up of response then return ""
return text returned of response`;
  const child = spawnSync('/usr/bin/osascript', ['-e', script], {
    encoding: 'utf8', timeout: 615_000, stdio: ['ignore', 'pipe', 'pipe'],
  });
  return child.status === 0 ? child.stdout.trim() : null;
}
