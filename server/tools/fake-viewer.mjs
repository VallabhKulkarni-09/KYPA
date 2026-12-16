#!/usr/bin/env node
// Fake browser viewer for Phase 1 development and manual demos.
//
//   node server/tools/fake-viewer.mjs --base-url http://127.0.0.1:8080 \
//     --code K7M2Q9XD --secret 'the same secret'
//
// It performs the browser-side check, opens a viewer WebSocket and prints
// decrypted notifications. Never use real secrets in shared logs.

import { WebSocket } from 'ws';
import {
  decryptEventEnvelope,
  deriveKeys,
  fromB64u,
  verifyCheck,
} from './demo-crypto.mjs';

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
const code = argument('code', '');
const secret = argument('secret', '');
if (!code || !secret) {
  console.error('Usage: node server/tools/fake-viewer.mjs --code CODE --secret SECRET [--base-url URL]');
  process.exit(2);
}

const infoResponse = await fetch(new URL(`/api/rooms/${encodeURIComponent(code)}`, baseUrl), {
  headers: { Accept: 'application/json' },
});
if (infoResponse.status !== 200) {
  console.error(`Room lookup failed: HTTP ${infoResponse.status} ${await infoResponse.text()}`);
  process.exit(1);
}
const info = await infoResponse.json();
const keys = deriveKeys(secret, fromB64u(info.salt), info.kdf.iter);
if (!verifyCheck(keys.checkKey, info.check)) {
  console.error('Wrong secret: check value did not decrypt.');
  process.exit(1);
}

const wsUrl = new URL('/ws', baseUrl);
wsUrl.protocol = wsUrl.protocol === 'https:' ? 'wss:' : 'ws:';
const socket = new WebSocket(wsUrl);
let lastSeq = 0;

socket.on('open', () => {
  socket.send(JSON.stringify({ type: 'hello', role: 'viewer', code }));
});

socket.on('message', (data) => {
  let message;
  try {
    message = JSON.parse(data.toString());
  } catch {
    return;
  }
  if (message.type === 'ready') {
    console.log(`Viewer ready: viewers=${message.viewers} phoneOnline=${message.phoneOnline}`);
    return;
  }
  if (message.type === 'presence') {
    console.log(`Presence: phoneOnline=${message.phoneOnline} viewers=${message.viewers}`);
    return;
  }
  if (message.type === 'event') {
    const envelope = message.envelope;
    if (!envelope || envelope.seq <= lastSeq) return;
    if (envelope.seq > lastSeq + 1 && lastSeq > 0) console.log('--- gap ---');
    lastSeq = envelope.seq;
    try {
      const event = decryptEventEnvelope({ eventsKey: keys.eventsKey, code, envelope });
      const content = event.hidden ? '[hidden]' : `${event.title} — ${event.text}`;
      console.log(`[${event.kind}] ${event.app}: ${content}`);
    } catch {
      console.error('Could not decrypt an event envelope.');
    }
    return;
  }
  if (message.type === 'closed') {
    console.log(`Session closed: ${message.reason}`);
    socket.close();
    return;
  }
  if (message.type === 'error') {
    console.error(`Server error: ${message.code} ${message.message}`);
    socket.close();
  }
});

socket.on('error', (error) => {
  console.error(`WebSocket error: ${error.message}`);
  process.exitCode = 1;
});
