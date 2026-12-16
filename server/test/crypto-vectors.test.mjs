import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  createCipheriv,
  createDecipheriv,
  hkdfSync,
  pbkdf2Sync,
} from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const VECTORS_PATH = resolve(HERE, '../../shared/crypto-vectors.json');
const vectorsFile = JSON.parse(readFileSync(VECTORS_PATH, 'utf8'));

function b64uEncode(bytes) {
  return Buffer.from(bytes).toString('base64url');
}

function b64uDecode(value) {
  assert.equal(typeof value, 'string');
  assert.ok(!value.includes('='), 'wire base64url must not have padding');
  assert.match(value, /^[A-Za-z0-9_-]*$/);
  return Buffer.from(value, 'base64url');
}

function normalizeSecret(secret) {
  return secret.normalize('NFKC');
}

function deriveMasterKey(secret, salt, iterations) {
  const secretBytes = Buffer.from(normalizeSecret(secret), 'utf8');
  return pbkdf2Sync(secretBytes, salt, iterations, 32, 'sha256');
}

function hkdfKey(masterKey, salt, info) {
  const out = hkdfSync('sha256', masterKey, salt, Buffer.from(info, 'utf8'), 32);
  return Buffer.from(out);
}

function aesGcmEncrypt(key, nonce, aad, plaintext) {
  const cipher = createCipheriv('aes-256-gcm', key, nonce);
  cipher.setAAD(Buffer.from(aad, 'utf8'));
  const body = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  return Buffer.concat([body, cipher.getAuthTag()]);
}

function aesGcmDecrypt(key, nonce, aad, ciphertextWithTag) {
  assert.ok(ciphertextWithTag.length >= 16);
  const ciphertext = ciphertextWithTag.subarray(0, -16);
  const tag = ciphertextWithTag.subarray(-16);
  const decipher = createDecipheriv('aes-256-gcm', key, nonce);
  decipher.setAAD(Buffer.from(aad, 'utf8'));
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]);
}

function padPlaintext(bytes, buckets) {
  const bucket = buckets.find((size) => bytes.length <= size);
  assert.ok(bucket !== undefined, `plaintext exceeds max bucket: ${bytes.length}`);
  const out = Buffer.alloc(bucket, 0x20);
  bytes.copy(out);
  return out;
}

function unpadPlaintext(padded) {
  let end = padded.length;
  while (end > 0 && padded[end - 1] === 0x20) end -= 1;
  return padded.subarray(0, end);
}

function buildEventNonce(prefix, seq) {
  const nonce = Buffer.alloc(12);
  prefix.copy(nonce, 0);
  nonce.writeBigUInt64BE(BigInt(seq), 4);
  return nonce;
}

function eventAad(code, seq) {
  return `nm1|${code}|${seq}`;
}

test('protocol metadata matches implementation', () => {
  assert.equal(vectorsFile.format, 1);
  assert.equal(vectorsFile.protocolVersion, 1);
  assert.equal(vectorsFile.kdf.alg, 'PBKDF2-HMAC-SHA256');
  assert.equal(vectorsFile.kdf.defaultIterations, 600000);
  assert.equal(vectorsFile.hkdf.alg, 'HKDF-SHA256');
  assert.equal(vectorsFile.hkdf.checkInfo, 'nm-check-v1');
  assert.equal(vectorsFile.hkdf.eventsInfo, 'nm-events-v1');
  assert.equal(vectorsFile.aesGcm.alg, 'AES-256-GCM');
  assert.equal(vectorsFile.check.aad, 'nm1|check');
  assert.deepEqual(vectorsFile.event.paddingBuckets, [256, 512, 1024, 2048, 4096, 8192]);
  assert.deepEqual(b64uDecode(vectorsFile.hkdf.salt), Buffer.alloc(32, 0));
});

for (const vector of vectorsFile.vectors) {
  test(`vector ${vector.name}: NFKC and key derivation`, () => {
    assert.equal(normalizeSecret(vector.secret), vector.normalizedSecret);
    assert.equal(vector.iterations, vectorsFile.kdf.defaultIterations);

    const salt = b64uDecode(vector.salt);
    assert.equal(salt.length, 16);

    const masterKey = deriveMasterKey(vector.secret, salt, vector.iterations);
    assert.equal(masterKey.length, 32);
    assert.equal(b64uEncode(masterKey), vector.masterKey);

    const hkdfSalt = b64uDecode(vectorsFile.hkdf.salt);
    const checkKey = hkdfKey(masterKey, hkdfSalt, vectorsFile.hkdf.checkInfo);
    const eventsKey = hkdfKey(masterKey, hkdfSalt, vectorsFile.hkdf.eventsInfo);
    assert.equal(b64uEncode(checkKey), vector.checkKey);
    assert.equal(b64uEncode(eventsKey), vector.eventsKey);
    assert.notDeepEqual(checkKey, eventsKey);
  });

  test(`vector ${vector.name}: check value`, () => {
    const checkKey = b64uDecode(vector.checkKey);
    const nonce = b64uDecode(vector.check.nonce);
    const ct = b64uDecode(vector.check.ct);
    const wire = b64uDecode(vector.check.wire);
    assert.equal(nonce.length, 12);
    assert.equal(ct.length, 11 + 16);
    assert.equal(wire.length, 39);
    assert.deepEqual(wire, Buffer.concat([nonce, ct]));

    const plaintext = Buffer.from(vectorsFile.check.plaintext, 'utf8');
    const encrypted = aesGcmEncrypt(checkKey, nonce, vectorsFile.check.aad, plaintext);
    assert.equal(b64uEncode(encrypted), vector.check.ct);

    const decrypted = aesGcmDecrypt(checkKey, nonce, vectorsFile.check.aad, ct);
    assert.deepEqual(decrypted, plaintext);
  });

  test(`vector ${vector.name}: event envelopes`, () => {
    const eventsKey = b64uDecode(vector.eventsKey);
    const sessionPrefix = vector.events[0].prefix;

    for (const event of vector.events) {
      const code = event.code;
      const prefix = b64uDecode(event.prefix);
      assert.equal(prefix.length, 4);
      assert.equal(event.prefix, sessionPrefix, 'all events share one session prefix');
      assert.equal(event.aad, eventAad(code, event.seq));

      const nonce = b64uDecode(event.nonce);
      assert.deepEqual(nonce, buildEventNonce(prefix, event.seq));

      const paddedPlaintext = b64uDecode(event.plaintext);
      const computedPadding = padPlaintext(
        Buffer.from(event.plaintextJson, 'utf8'),
        vectorsFile.event.paddingBuckets,
      );
      assert.deepEqual(paddedPlaintext, computedPadding);
      assert.deepEqual(unpadPlaintext(paddedPlaintext), Buffer.from(event.plaintextJson, 'utf8'));
      assert.deepEqual(JSON.parse(unpadPlaintext(paddedPlaintext).toString('utf8')), JSON.parse(event.plaintextJson));

      const ct = b64uDecode(event.ct);
      const encrypted = aesGcmEncrypt(eventsKey, nonce, event.aad, paddedPlaintext);
      assert.equal(b64uEncode(encrypted), event.ct);

      const decrypted = aesGcmDecrypt(eventsKey, nonce, event.aad, ct);
      assert.deepEqual(decrypted, paddedPlaintext);
      assert.equal(JSON.parse(unpadPlaintext(decrypted).toString('utf8')).kind, JSON.parse(event.plaintextJson).kind);
    }
  });
}
