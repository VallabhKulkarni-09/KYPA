import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocket } from 'ws';
import { buildApp } from '../dist/app.js';
import { createConfig } from '../dist/config.js';
import {
  createEventEnvelope,
  createRoomPayload,
  decryptEventEnvelope,
} from '../tools/demo-crypto.mjs';
import {
  evaluate,
  findBrowser,
  waitFor,
  withBrowser,
} from '../../web/test/browser-harness.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const WEB_ROOT = resolve(HERE, '../../web');
const TEST_ITERATIONS = 100_000;
const SECRET = 'browser e2e secret phrase';

let browserBinary = null;
try {
  browserBinary = findBrowser();
} catch {
  browserBinary = null;
}

class HostSocket {
  constructor(url) {
    this.messages = [];
    this.waiters = [];
    this.socket = new WebSocket(url);
    this.socket.on('message', (data) => {
      let message;
      try {
        message = JSON.parse(data.toString());
      } catch {
        return;
      }
      const index = this.waiters.findIndex((waiter) => waiter.type === message.type);
      if (index >= 0) {
        const [waiter] = this.waiters.splice(index, 1);
        clearTimeout(waiter.timer);
        waiter.resolve(message);
      } else {
        this.messages.push(message);
      }
    });
  }

  open() {
    return new Promise((resolveOpen, reject) => {
      const timer = setTimeout(() => reject(new Error('host websocket open timeout')), 5000);
      this.socket.once('open', () => {
        clearTimeout(timer);
        resolveOpen();
      });
      this.socket.once('error', (error) => {
        clearTimeout(timer);
        reject(error);
      });
    });
  }

  send(message) {
    this.socket.send(JSON.stringify(message));
  }

  next(type, timeoutMs = 5000) {
    const index = this.messages.findIndex((message) => message.type === type);
    if (index >= 0) return Promise.resolve(this.messages.splice(index, 1)[0]);
    return new Promise((resolveNext, reject) => {
      const waiter = {
        type,
        resolve: resolveNext,
        timer: setTimeout(() => {
          this.waiters = this.waiters.filter((entry) => entry !== waiter);
          reject(new Error(`timeout waiting for ${type}`));
        }, timeoutMs),
      };
      this.waiters.push(waiter);
    });
  }

  close() {
    return new Promise((resolveClose) => {
      if (this.socket.readyState === WebSocket.CLOSED) {
        resolveClose();
        return;
      }
      const timer = setTimeout(resolveClose, 1000);
      this.socket.once('close', () => {
        clearTimeout(timer);
        resolveClose();
      });
      this.socket.close();
    });
  }
}

function notification(overrides = {}) {
  return {
    kind: 'posted',
    id: '0|com.example.e2e|42|null|9001',
    pkg: 'com.example.e2e',
    app: 'E2E App',
    title: 'Browser test title',
    text: 'Browser test text',
    ts: Date.now(),
    hidden: false,
    ...overrides,
  };
}

test(
  'browser pairing, wrong secret, live feed, removal, presence and escaping',
  { skip: browserBinary ? false : 'Chrome/Chromium not available', timeout: 120_000 },
  async () => {
    const config = createConfig({
      logging: false,
      host: '127.0.0.1',
      port: 0,
      webRoot: WEB_ROOT,
      phoneGraceMs: 5000,
    });
    const built = await buildApp(config);
    await built.app.listen({ host: '127.0.0.1', port: 0 });
    const address = built.app.server.address();
    assert.ok(address && typeof address === 'object');
    const baseUrl = `http://127.0.0.1:${address.port}`;
    const wsUrl = `ws://127.0.0.1:${address.port}/ws`;

    const payload = createRoomPayload(SECRET, { iterations: TEST_ITERATIONS });
    const createResponse = await fetch(`${baseUrl}/api/rooms`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(payload.body),
    });
    assert.equal(createResponse.status, 201);
    const room = await createResponse.json();

    const host = new HostSocket(wsUrl);
    await host.open();
    host.send({ type: 'hello', role: 'host', code: room.code, hostToken: room.hostToken });
    await host.next('ready');

    const prefix = randomBytes(4);
    let seq = 0;
    const sendEvent = (value, socket = host) => {
      seq += 1;
      const envelope = createEventEnvelope({
        eventsKey: payload.eventsKey,
        code: room.code,
        seq,
        prefix,
        notification: value,
      }).envelope;
      socket.send({ type: 'event', envelope });
      return envelope;
    };

    try {
      await withBrowser(browserBinary, `${baseUrl}/${room.code}`, async ({ cdp, sessionId }) => {
        await waitFor(
          cdp,
          sessionId,
          "document.getElementById('pair')?.hidden === false",
          Boolean,
        );
        assert.equal(
          await evaluate(cdp, sessionId, "document.getElementById('pair-code').textContent"),
          `${room.code.slice(0, 4)}-${room.code.slice(4)}`,
        );

        // Wrong secret must be rejected in the browser before any socket opens.
        await evaluate(
          cdp,
          sessionId,
          `(() => {
            document.getElementById('secret-input').value = 'definitely the wrong secret';
            document.getElementById('secret-form').requestSubmit();
            return true;
          })()`,
        );
        await waitFor(
          cdp,
          sessionId,
          "document.getElementById('pair-error').textContent",
          (text) => typeof text === 'string' && text.includes('Wrong secret'),
        );

        // Correct secret unlocks the feed.
        await evaluate(
          cdp,
          sessionId,
          `(() => {
            const input = document.getElementById('secret-input');
            input.value = ${JSON.stringify(SECRET)};
            document.getElementById('secret-form').requestSubmit();
            return true;
          })()`,
        );
        await waitFor(
          cdp,
          sessionId,
          "document.getElementById('feed-panel').hidden === false && document.getElementById('status').textContent",
          (text) => text === 'Live',
        );

        // Posted notifications render with textContent (no HTML injection).
        sendEvent(notification({ title: '<img src=x onerror=alert(1)>', text: 'Hello <b>world</b>' }));
        await waitFor(
          cdp,
          sessionId,
          "document.querySelector('.notification .title')?.textContent ?? ''",
          (text) => text === '<img src=x onerror=alert(1)>',
        );
        assert.equal(
          await evaluate(cdp, sessionId, "document.querySelectorAll('.notification img').length"),
          0,
        );
        assert.equal(
          await evaluate(cdp, sessionId, "document.querySelector('.notification .text').textContent"),
          'Hello <b>world</b>',
        );

        // Updates reuse the same feed item.
        sendEvent(notification({ kind: 'updated', title: 'Updated title', text: 'Updated text' }));
        await waitFor(
          cdp,
          sessionId,
          "document.querySelectorAll('.notification').length === 1 && document.querySelector('.notification .title').textContent",
          (text) => text === 'Updated title',
        );

        // Removal deletes the item after its fade-out.
        sendEvent(notification({ kind: 'removed' }));
        await waitFor(
          cdp,
          sessionId,
          "document.querySelectorAll('.notification').length",
          (count) => count === 0,
        );

        // Phone disconnect and reconnect are reflected in the feed header.
        await host.close();
        await waitFor(
          cdp,
          sessionId,
          "document.getElementById('phone-state').textContent",
          (text) => typeof text === 'string' && text.includes('offline'),
        );

        const host2 = new HostSocket(wsUrl);
        await host2.open();
        host2.send({ type: 'hello', role: 'host', code: room.code, hostToken: room.hostToken });
        await host2.next('ready');
        try {
          await waitFor(
            cdp,
            sessionId,
            "document.getElementById('phone-state').textContent",
            (text) => text === 'Phone connected',
          );
          // The browser and the Node test derive the same key, so this renders.
          const relayed = sendEvent(
            notification({ title: 'After reconnect', text: 'Still live' }),
            host2,
          );
          const decrypted = decryptEventEnvelope({
            eventsKey: payload.eventsKey,
            code: room.code,
            envelope: relayed,
          });
          assert.equal(decrypted.title, 'After reconnect');
          await waitFor(
            cdp,
            sessionId,
            "document.querySelector('.notification .title')?.textContent ?? ''",
            (text) => text === 'After reconnect',
          );
        } finally {
          await host2.close();
        }
      });
    } finally {
      await host.close();
      await built.app.close();
    }
  },
);
