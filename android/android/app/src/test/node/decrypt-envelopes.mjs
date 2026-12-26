// Test helper for CryptoInteropTest (Property 1). Reads JSON cases from stdin, decrypts each
// envelope with the Node reference in server/tools/demo-crypto.mjs and writes the unpadded
// plaintext JSON strings to stdout. Synthetic test data only.
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';

const root = process.env.NM_REPO_ROOT;
if (!root) {
  console.error('NM_REPO_ROOT is required');
  process.exit(2);
}
const crypto = await import(pathToFileURL(join(root, 'server/tools/demo-crypto.mjs')).href);

let input = '';
for await (const chunk of process.stdin) input += chunk;
const cases = JSON.parse(input);
const out = cases.map((c) => {
  const keys = crypto.deriveKeys(c.secret, crypto.fromB64u(c.salt), c.iter);
  const checkOk = c.check === undefined ? true : crypto.verifyCheck(keys.checkKey, c.check);
  const plaintexts = c.envelopes.map((envelope) => {
    const nonce = crypto.fromB64u(envelope.nonce);
    const ct = crypto.fromB64u(envelope.ct);
    const padded = crypto.decryptAesGcm(keys.eventsKey, nonce, crypto.eventAad(c.code, envelope.seq), ct);
    return crypto.unpadPlaintext(padded).toString('utf8');
  });
  return { checkOk, plaintexts };
});
process.stdout.write(JSON.stringify(out));
