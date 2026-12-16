// Minimal Chrome DevTools Protocol harness shared by the browser tests.
// No npm dependencies; requires a system Chrome/Chromium binary or CHROME_BIN.

import { spawn } from 'node:child_process';
import { existsSync, mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

export function findBrowser() {
  const candidates = [
    process.env.CHROME_BIN,
    process.env.CHROME_PATH,
    '/usr/bin/google-chrome',
    '/usr/bin/google-chrome-stable',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
    '/snap/bin/chromium',
    '/opt/google/chrome/chrome',
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
  ].filter(Boolean);
  for (const candidate of candidates) {
    if (existsSync(candidate)) return candidate;
  }
  throw new Error(
    `No Chrome/Chromium binary found. Set CHROME_BIN. Checked: ${candidates.join(', ')}`,
  );
}

export function delay(ms) {
  return new Promise((resolveDelay) => setTimeout(resolveDelay, ms));
}

export class CdpPipeClient {
  constructor(child) {
    this.child = child;
    this.nextId = 1;
    this.pending = new Map();
    this.buffer = '';
    this.events = [];
    this.stderr = '';
    child.stdio[4].setEncoding('utf8');
    child.stdio[4].on('data', (chunk) => this.#onData(chunk));
    child.stdio[2].setEncoding('utf8');
    child.stdio[2].on('data', (chunk) => {
      this.stderr += chunk;
      if (this.stderr.length > 8000) this.stderr = this.stderr.slice(-8000);
    });
  }

  #onData(chunk) {
    this.buffer += chunk;
    for (;;) {
      const separator = this.buffer.indexOf('\0');
      if (separator === -1) return;
      const raw = this.buffer.slice(0, separator);
      this.buffer = this.buffer.slice(separator + 1);
      if (!raw) continue;
      let message;
      try {
        message = JSON.parse(raw);
      } catch {
        continue;
      }
      if (message.id !== undefined) {
        const pending = this.pending.get(message.id);
        if (!pending) continue;
        this.pending.delete(message.id);
        if (message.error) {
          pending.reject(new Error(`${pending.method}: ${JSON.stringify(message.error)}`));
        } else {
          pending.resolve(message.result ?? {});
        }
      } else if (message.method) {
        this.events.push(message);
        if (this.events.length > 100) this.events.shift();
      }
    }
  }

  send(method, params = {}, sessionId) {
    const id = this.nextId;
    this.nextId += 1;
    const message = { id, method, params };
    if (sessionId) message.sessionId = sessionId;
    return new Promise((resolvePromise, rejectPromise) => {
      this.pending.set(id, { resolve: resolvePromise, reject: rejectPromise, method });
      this.child.stdio[3].write(`${JSON.stringify(message)}\0`);
    });
  }

  exceptionText() {
    const exceptions = this.events
      .filter((event) => event.method === 'Runtime.exceptionThrown')
      .map((event) => {
        const details = event.params.exceptionDetails;
        return details.exception?.description ?? details.text ?? 'exception';
      });
    return exceptions.length ? `\nRuntime exceptions:\n${exceptions.join('\n')}` : '';
  }
}

/**
 * Open `url` in headless Chrome, attach a CDP session and hand it to `run`.
 * The browser is always killed and its temporary profile removed afterwards.
 */
export async function withBrowser(binary, url, run) {
  const profile = mkdtempSync(join(tmpdir(), 'nm-chrome-'));
  const args = [
    '--headless=new',
    '--no-sandbox',
    '--disable-gpu',
    '--disable-dev-shm-usage',
    '--disable-extensions',
    '--no-first-run',
    '--disable-background-networking',
    `--user-data-dir=${profile}`,
    '--remote-debugging-pipe',
    'about:blank',
  ];
  const child = spawn(binary, args, {
    stdio: ['ignore', 'ignore', 'pipe', 'pipe', 'pipe'],
  });
  const cdp = new CdpPipeClient(child);
  const cleanup = () => {
    try {
      child.kill('SIGKILL');
    } catch {
      // already gone
    }
    rmSync(profile, { recursive: true, force: true });
  };
  try {
    const { targetId } = await cdp.send('Target.createTarget', { url }, undefined);
    const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
    await cdp.send('Runtime.enable', {}, sessionId);
    await cdp.send('Page.enable', {}, sessionId);
    return await run({ cdp, sessionId, child });
  } finally {
    cleanup();
  }
}

/** Evaluate an expression in the page and return its value. */
export async function evaluate(cdp, sessionId, expression) {
  const result = await cdp.send(
    'Runtime.evaluate',
    { expression, returnByValue: true, awaitPromise: true },
    sessionId,
  );
  if (result.exceptionDetails) {
    const details = result.exceptionDetails;
    throw new Error(details.exception?.description ?? details.text ?? 'page evaluation failed');
  }
  return result.result?.value;
}

/** Poll a page expression until `predicate(value)` returns true or the timeout ends. */
export async function waitFor(cdp, sessionId, expression, predicate, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  let lastValue;
  while (Date.now() < deadline) {
    try {
      lastValue = await evaluate(cdp, sessionId, expression);
      if (predicate(lastValue)) return lastValue;
    } catch {
      // page may still be loading or navigating
    }
    await delay(100);
  }
  throw new Error(
    `timed out waiting for page state; last value: ${JSON.stringify(lastValue)}${cdp.exceptionText()}`,
  );
}
