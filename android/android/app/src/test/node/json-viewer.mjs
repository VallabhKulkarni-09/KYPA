// Test-only viewer for SessionControllerRelayIT. Like server/tools/fake-viewer.mjs, but it
// prints one JSON line per message with the envelope seq and the exact decrypted plaintext,
// so the JVM test can compare all 8 fields. Synthetic test data only.
//
//   NM_REPO_ROOT=... node json-viewer.mjs --base-url http://127.0.0.1:PORT --code CODE --secret S
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = process.env.NM_REPO_ROOT;
const requireFromServer = createRequire(join(root, 'server/package.json'));
const { WebSocket } = requireFromServer('ws');
const crypto = await import(pathToFileURL(join(root, 'server/tools/demo-crypto.mjs')).href);

function arg(name) {
  const i = process.argv.indexOf(`--${name}`);
  return i === -1 ? undefined : process.argv[i + 1];
}
const baseUrl = new URL(arg('base-url'));
const code = arg('code');
const secret = arg('secret');
const emit = (o) => process.stdout.write(`${JSON.stringify(o)}\n`);

const info = await (await fetch(new URL(`/api/rooms/${code}`, baseUrl))).json();
const keys = crypto.deriveKeys(secret, crypto.fromB64u(info.salt), info.kdf.iter);
if (!crypto.verifyCheck(keys.checkKey, info.check)) {
  emit({ error: 'wrong_secret' });
  process.exit(1);
}
const wsUrl = new URL('/ws', baseUrl);
wsUrl.protocol = 'ws:';
const socket = new WebSocket(wsUrl);
socket.on('open', () => socket.send(JSON.stringify({ type: 'hello', role: 'viewer', code })));
socket.on('message', (data) => {
  const m = JSON.parse(data.toString());
  if (m.type === 'ready') emit({ ready: true, viewers: m.viewers });
  else if (m.type === 'event') {
    const e = m.envelope;
    const padded = crypto.decryptAesGcm(
      keys.eventsKey,
      crypto.fromB64u(e.nonce),
      crypto.eventAad(code, e.seq),
      crypto.fromB64u(e.ct),
    );
    emit({ seq: e.seq, plaintext: crypto.unpadPlaintext(padded).toString('utf8') });
  } else if (m.type === 'closed') {
    emit({ closed: m.reason });
    socket.close();
  } else if (m.type === 'error') emit({ serverError: m.code });
});
socket.on('close', () => process.exit(0));
