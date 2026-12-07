// Asks the page inside the TV app (a test build, on the emulator) one question and prints the answer.
// Usage: node cdp.mjs "<a JavaScript expression>"
import { execFileSync } from 'node:child_process';

const expression = process.argv[2];
const adb = (...a) => execFileSync('adb', a, { encoding: 'utf8' }).trim();

async function ask() {
  const pid = adb('shell', 'pidof', 'work.osmosis.stream.tv').split(/\s+/)[0];
  if (!pid) { throw new Error('the app is not running'); }
  adb('forward', 'tcp:9222', 'localabstract:webview_devtools_remote_' + pid);
  const pages = await (await fetch('http://127.0.0.1:9222/json')).json();
  const page = pages.find((p) => p.type === 'page' && p.webSocketDebuggerUrl);
  if (!page) { throw new Error('no page is open in the app'); }
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  return await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('the page did not answer')), 10000);
    ws.onerror = () => reject(new Error('could not reach the page'));
    ws.onopen = () => ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression, returnByValue: true, awaitPromise: true } }));
    ws.onmessage = (m) => {
      const answer = JSON.parse(m.data);
      if (answer.id !== 1) { return; }
      clearTimeout(timer); ws.close();
      if (answer.result.exceptionDetails) { reject(new Error('the page threw: ' + (answer.result.exceptionDetails.exception || {}).description)); return; }
      const v = answer.result.result.value;
      resolve(typeof v === 'string' ? v : JSON.stringify(v));
    };
  });
}

// The page may be between two loads: a few tries before giving up.
let last;
for (let i = 0; i < 5; i++) {
  try { console.log(await ask()); process.exit(0); } catch (e) { last = e; await new Promise((r) => setTimeout(r, 1500)); }
}
console.error('cdp: ' + last.message);
console.log('ERROR');
process.exit(0);
