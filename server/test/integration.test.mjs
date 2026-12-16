import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { WebSocket } from 'ws';
import { buildApp } from '../dist/app.js';
import { createConfig } from '../dist/config.js';
import {
  createEventEnvelope,
  createRoomPayload,
  decryptEventEnvelope,
  deriveKeys,
  fromB64u,
  verifyCheck,
} from '../tools/demo-crypto.mjs';

const TEST_ITERATIONS = 100_000;

class WsClient {
  constructor(url) {
    this.messages = [];
    this.waiters = [];
    this.closed = false;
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
    this.socket.on('close', () => {
      this.closed = true;
    });
  }

  async open() {
    if (this.socket.readyState === WebSocket.OPEN) return this;
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('websocket open timeout')), 3000);
      this.socket.once('open', () => {
        clearTimeout(timer);
        resolve();
      });
      this.socket.once('error', (error) => {
        clearTimeout(timer);
        reject(error);
      });
    });
    return this;
  }

  send(message) {
    this.socket.send(JSON.stringify(message));
  }

  next(type, timeoutMs = 3000) {
    const index = this.messages.findIndex((message) => message.type === type);
    if (index >= 0) return Promise.resolve(this.messages.splice(index, 1)[0]);
    return new Promise((resolve, reject) => {
      const waiter = {
        type,
        resolve,
        reject,
        timer: setTimeout(() => {
          this.waiters = this.waiters.filter((entry) => entry !== waiter);
          reject(new Error(`timeout waiting for ${type}; got ${JSON.stringify(this.messages)}`));
        }, timeoutMs),
      };
      this.waiters.push(waiter);
    });
  }

  async close() {
    if (this.closed || this.socket.readyState === WebSocket.CLOSED) return;
    await new Promise((resolve) => {
      const timer = setTimeout(resolve, 1000);
      this.socket.once('close', () => {
        clearTimeout(timer);
        resolve();
      });
      this.socket.close();
    });
  }
}

async function withServer(overrides, run) {
  const config = createConfig({
    logging: false,
    host: '127.0.0.1',
    port: 0,
    minIterations: 100_000,
    ...overrides,
  });
  const built = await buildApp(config);
  await built.app.listen({ host: '127.0.0.1', port: 0 });
  const address = built.app.server.address();
  assert.ok(address && typeof address === 'object');
  const baseUrl = `http://127.0.0.1:${address.port}`;
  const clients = [];
  const client = (url) => {
    const ws = new WsClient(url);
    clients.push(ws);
    return ws;
  };
  try {
    await run({ baseUrl, config, built, client });
  } finally {
    for (const ws of clients) await ws.close();
    await built.app.close();
  }
}

async function createRoom(baseUrl, secret = 'integration test secret 123') {
  const payload = createRoomPayload(secret, { iterations: TEST_ITERATIONS });
  const response = await fetch(`${baseUrl}/api/rooms`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify(payload.body),
  });
  const body = await response.json();
  return { response, body, payload };
}

function hostHello(room) {
  return { type: 'hello', role: 'host', code: room.code, hostToken: room.hostToken };
}

function viewerHello(code) {
  return { type: 'hello', role: 'viewer', code };
}

function makeNotification(overrides = {}) {
  return {
    kind: 'posted',
    id: '0|com.example.chat|1|null|10001',
    pkg: 'com.example.chat',
    app: 'Example Chat',
    title: 'Hello',
    text: 'A notification from the fake phone.',
    ts: Date.now(),
    hidden: false,
    ...overrides,
  };
}

function makeEvent(room, payload, seq, notification) {
  return createEventEnvelope({
    eventsKey: payload.eventsKey,
    code: room.code,
    seq,
    prefix: randomBytes(4),
    notification,
  }).envelope;
}

test('pairing, relay, buffered reload and wrong-secret check', async () => {
  await withServer({}, async ({ baseUrl, client }) => {
    const { response, body: room, payload } = await createRoom(baseUrl);
    assert.equal(response.status, 201);
    assert.match(room.code, /^[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}$/);
    assert.equal(typeof room.hostToken, 'string');

    const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host.send(hostHello(room));
    const hostReady = await host.next('ready');
    assert.equal(hostReady.role, 'host');
    assert.equal(hostReady.phoneOnline, true);

    const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    viewer.send(viewerHello(room.code));
    const viewerReady = await viewer.next('ready');
    assert.equal(viewerReady.role, 'viewer');
    assert.equal(viewerReady.phoneOnline, true);
    const presence = await viewer.next('presence');
    assert.equal(presence.phoneOnline, true);
    assert.equal(presence.viewers, 1);

    const envelope = makeEvent(room, payload, 1, makeNotification());
    host.send({ type: 'event', envelope });
    const relayed = await viewer.next('event');
    assert.deepEqual(relayed.envelope, envelope);
    const decrypted = decryptEventEnvelope({ eventsKey: payload.eventsKey, code: room.code, envelope: relayed.envelope });
    assert.equal(decrypted.title, 'Hello');

    // A late viewer gets the in-memory ciphertext buffer after ready.
    const late = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    late.send(viewerHello(room.code));
    await late.next('ready');
    const replayed = await late.next('event');
    assert.deepEqual(replayed.envelope, envelope);

    // The server cannot verify a secret; the browser's check value rejects a wrong one.
    const wrongKeys = deriveKeys('a different secret entirely', fromB64u(payload.body.salt), TEST_ITERATIONS);
    assert.equal(verifyCheck(wrongKeys.checkKey, payload.body.check), false);
    assert.equal(verifyCheck(payload.checkKey, payload.body.check), true);
  });
});

test('phone reconnect within grace keeps the room and viewers', async () => {
  await withServer({ phoneGraceMs: 5000 }, async ({ baseUrl, client }) => {
    const { body: room, payload } = await createRoom(baseUrl);
    const host1 = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host1.send(hostHello(room));
    await host1.next('ready');

    const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    viewer.send(viewerHello(room.code));
    await viewer.next('ready');
    await viewer.next('presence');

    await host1.close();
    const offline = await viewer.next('presence');
    assert.equal(offline.phoneOnline, false);

    const host2 = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host2.send(hostHello(room));
    await host2.next('ready');
    const online = await viewer.next('presence');
    assert.equal(online.phoneOnline, true);

    const envelope = makeEvent(room, payload, 1, makeNotification({ text: 'After reconnect' }));
    host2.send({ type: 'event', envelope });
    const relayed = await viewer.next('event');
    assert.deepEqual(relayed.envelope, envelope);
  });
});

test('viewer limit rejects the fourth viewer', async () => {
  await withServer({ maxViewers: 3 }, async ({ baseUrl, client }) => {
    const { body: room } = await createRoom(baseUrl);
    const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host.send(hostHello(room));
    await host.next('ready');

    for (let index = 0; index < 3; index += 1) {
      const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
      viewer.send(viewerHello(room.code));
      await viewer.next('ready');
    }

    const extra = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    extra.send(viewerHello(room.code));
    const error = await extra.next('error');
    assert.equal(error.code, 'viewer_limit');
  });
});

test('expired rooms are gone from REST and WebSocket', async () => {
  await withServer({ allowedTtlSeconds: [1], defaultTtlSeconds: 1, sweepIntervalMs: 100 }, async ({ baseUrl, client }) => {
    const payload = createRoomPayload('expiry test secret', { iterations: TEST_ITERATIONS, ttlSeconds: 1 });
    const createResponse = await fetch(`${baseUrl}/api/rooms`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload.body),
    });
    assert.equal(createResponse.status, 201);
    const room = await createResponse.json();
    await new Promise((resolve) => setTimeout(resolve, 1150));

    const lookup = await fetch(`${baseUrl}/api/rooms/${room.code}`);
    assert.equal(lookup.status, 404);

    const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host.send(hostHello(room));
    const error = await host.next('error');
    assert.equal(error.code, 'invalid_code');
  });
});

test('rate limits: room creation, room lookup and host frames', async () => {
  await withServer(
    {
      createRoomRateLimit: { limit: 1, windowMs: 60_000 },
      getRoomRateLimit: { limit: 1, windowMs: 60_000 },
      frameRateLimit: { limit: 1, windowMs: 60_000 },
    },
    async ({ baseUrl, client }) => {
      const first = await createRoom(baseUrl);
      assert.equal(first.response.status, 201);
      const second = await createRoom(baseUrl);
      assert.equal(second.response.status, 429);

      const lookup1 = await fetch(`${baseUrl}/api/rooms/${first.body.code}`);
      assert.equal(lookup1.status, 200);
      const lookup2 = await fetch(`${baseUrl}/api/rooms/${first.body.code}`);
      assert.equal(lookup2.status, 429);

      const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
      host.send(hostHello(first.body));
      await host.next('ready');
      const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
      viewer.send(viewerHello(first.body.code));
      await viewer.next('ready');

      host.send({ type: 'event', envelope: makeEvent(first.body, first.payload, 1, makeNotification()) });
      await viewer.next('event');
      host.send({ type: 'event', envelope: makeEvent(first.body, first.payload, 2, makeNotification({ text: 'second' })) });
      const limited = await host.next('error');
      assert.equal(limited.code, 'rate_limited');
    },
  );
});

test('idle rooms close after no event or viewer activity', async () => {
  await withServer(
    { idleTimeoutMs: 300, sweepIntervalMs: 100 },
    async ({ baseUrl, client }) => {
      const { body: room } = await createRoom(baseUrl);
      const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
      host.send(hostHello(room));
      await host.next('ready');

      const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
      viewer.send(viewerHello(room.code));
      await viewer.next('ready');

      const closed = await viewer.next('closed', 5000);
      assert.equal(closed.reason, 'idle');
      const lookup = await fetch(`${baseUrl}/api/rooms/${room.code}`);
      assert.equal(lookup.status, 404);
    },
  );
});

test('invalid envelopes and unknown message types are rejected', async () => {
  await withServer({}, async ({ baseUrl, client }) => {
    const { body: room } = await createRoom(baseUrl);
    const host = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    host.send(hostHello(room));
    await host.next('ready');

    host.send({ type: 'event', envelope: { v: 1, seq: 1, nonce: 'not-12-bytes', ct: 'AA' } });
    const error = await host.next('error');
    assert.equal(error.code, 'bad_message');

    const second = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    second.send({ type: 'hello', role: 'viewer', code: room.code });
    await second.next('ready');
    second.send({ type: 'something_else' });
    const unknown = await second.next('error');
    assert.equal(unknown.code, 'unknown_type');
  });
});

test('DELETE requires the host token and closes the room', async () => {
  await withServer({}, async ({ baseUrl, client }) => {
    const { body: room } = await createRoom(baseUrl);
    const wrong = await fetch(`${baseUrl}/api/rooms/${room.code}`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${'A'.repeat(43)}` },
    });
    assert.equal(wrong.status, 404);

    const viewer = await client(`${baseUrl.replace('http', 'ws')}/ws`).open();
    viewer.send(viewerHello(room.code));
    await viewer.next('ready');

    const deleted = await fetch(`${baseUrl}/api/rooms/${room.code}`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${room.hostToken}` },
    });
    assert.equal(deleted.status, 204);
    const closed = await viewer.next('closed');
    assert.equal(closed.reason, 'disconnected');
    const lookup = await fetch(`${baseUrl}/api/rooms/${room.code}`);
    assert.equal(lookup.status, 404);
  });
});
