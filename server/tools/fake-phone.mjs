#!/usr/bin/env node
// Fake phone sender for Phase 1 development and manual demos.
//
//   node server/tools/fake-phone.mjs --base-url http://127.0.0.1:8080
//
// It creates a room, prints the code/URL and the generated secret, then streams
// fake notification events over the host WebSocket. All content is fake.

import { randomBytes } from 'node:crypto';
import { WebSocket } from 'ws';
import { createEventEnvelope, createRoomPayload, DEFAULT_ITERATIONS } from './demo-crypto.mjs';

function argument(name, fallback) {
  const index = process.argv.indexOf(`--${name}`);
  if (index === -1) return fallback;
  const value = process.argv[index + 1];
  if (value === undefined || value.startsWith('--')) {
    console.error(`Missing value for --${name}`);
    process.exit(2);
  }
  return value;
}

const baseUrl = new URL(argument('base-url', process.env.NM_BASE_URL ?? 'http://127.0.0.1:8080'));
const secret = argument('secret', randomBytes(16).toString('base64url'));
const iterations = Number.parseInt(argument('iterations', String(DEFAULT_ITERATIONS)), 10);
const intervalMs = Number.parseFloat(argument('interval', '2')) * 1000;
const count = Number.parseInt(argument('count', '0'), 10);
const ttlSeconds = Number.parseInt(argument('ttl', '28800'), 10);

if (!Number.isSafeInteger(iterations) || iterations < 100000 || iterations > 2000000) {
  console.error('iterations must be between 100000 and 2000000');
  process.exit(2);
}
if (!Number.isFinite(intervalMs) || intervalMs < 100) {
  console.error('interval must be >= 0.1 seconds');
  process.exit(2);
}
if (!Number.isSafeInteger(count) || count < 0) {
  console.error('count must be a non-negative integer');
  process.exit(2);
}

const payload = createRoomPayload(secret, { iterations, ttlSeconds });
const createResponse = await fetch(new URL('/api/rooms', baseUrl), {
  method: 'POST',
  headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
  body: JSON.stringify(payload.body),
});
if (createResponse.status !== 201) {
  console.error(`Room creation failed: HTTP ${createResponse.status} ${await createResponse.text()}`);
  process.exit(1);
}
const room = await createResponse.json();
const wsUrl = new URL('/ws', baseUrl);
wsUrl.protocol = wsUrl.protocol === 'https:' ? 'wss:' : 'ws:';

console.log(`Room:   ${baseUrl.origin}/${room.code}`);
console.log(`Secret: ${secret}`);
console.log(`Code:   ${room.code.slice(0, 4)}-${room.code.slice(4)}`);
console.log(`Expires: ${new Date(room.expiresAt).toISOString()}`);

const socket = new WebSocket(wsUrl);
let interval = null;
let seq = 0;
let sent = 0;
const prefix = randomBytes(4);

function stop(code = 0) {
  if (interval) clearInterval(interval);
  interval = null;
  try {
    socket.close();
  } catch {
    // already closed
  }
  process.exitCode = code;
}

socket.on('open', () => {
  socket.send(JSON.stringify({ type: 'hello', role: 'host', code: room.code, hostToken: room.hostToken }));
});

socket.on('message', (data) => {
  let message;
  try {
    message = JSON.parse(data.toString());
  } catch {
    return;
  }
  if (message.type === 'ready') {
    console.log('Phone connected. Streaming fake notifications…');
    interval = setInterval(() => {
      if (count > 0 && sent >= count) {
        console.log(`Sent ${sent} events. Closing.`);
        stop(0);
        return;
      }
      seq += 1;
      sent += 1;
      const event = createEventEnvelope({
        eventsKey: payload.eventsKey,
        code: room.code,
        seq,
        prefix,
        notification: {
          kind: 'posted',
          id: `demo-${sent}`,
          pkg: 'com.example.demo',
          app: 'Demo App',
          title: `Fake notification ${sent}`,
          text: `Sent by server/tools/fake-phone.mjs at ${new Date().toLocaleTimeString()}.`,
          ts: Date.now(),
          hidden: false,
        },
      });
      socket.send(JSON.stringify({ type: 'event', envelope: event.envelope }));
    }, intervalMs);
    return;
  }
  if (message.type === 'presence') {
    console.log(`Presence: phoneOnline=${message.phoneOnline} viewers=${message.viewers}`);
    return;
  }
  if (message.type === 'closed') {
    console.log(`Session closed: ${message.reason}`);
    stop(0);
    return;
  }
  if (message.type === 'error') {
    console.error(`Server error: ${message.code} ${message.message}`);
    stop(1);
  }
});

socket.on('close', () => {
  if (interval) clearInterval(interval);
  interval = null;
});

socket.on('error', (error) => {
  console.error(`WebSocket error: ${error.message}`);
  stop(1);
});

process.on('SIGINT', () => {
  console.log('\nStopping fake phone.');
  stop(0);
});
