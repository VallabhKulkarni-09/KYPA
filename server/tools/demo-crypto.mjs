// Node reference crypto used by the fake phone/viewer demo tools and integration
// tests. It mirrors shared/protocol.md; the production phone is Kotlin.

import {
  createCipheriv,
  createDecipheriv,
  hkdfSync,
  pbkdf2Sync,
  randomBytes,
} from 'node:crypto';

export const KDF_ALG = 'PBKDF2-HMAC-SHA256';
export const DEFAULT_ITERATIONS = 600000;
export const CHECK_PLAINTEXT = 'nm-check-v1';
export const CHECK_AAD = 'nm1|check';
export const HKDF_SALT = Buffer.alloc(32, 0);
export const PADDING_BUCKETS = [256, 512, 1024, 2048, 4096, 8192];

export function b64u(bytes) {
  return Buffer.from(bytes).toString('base64url');
}

export function fromB64u(value) {
  return Buffer.from(value, 'base64url');
}

export function normalizeSecret(secret) {
  return secret.normalize('NFKC');
}

export function deriveMasterKey(secret, salt, iterations = DEFAULT_ITERATIONS) {
  return pbkdf2Sync(Buffer.from(normalizeSecret(secret), 'utf8'), salt, iterations, 32, 'sha256');
}

export function hkdfKey(masterKey, info) {
  return Buffer.from(hkdfSync('sha256', masterKey, HKDF_SALT, Buffer.from(info, 'utf8'), 32));
}

export function deriveKeys(secret, salt, iterations = DEFAULT_ITERATIONS) {
  const masterKey = deriveMasterKey(secret, salt, iterations);
  return {
    masterKey,
    checkKey: hkdfKey(masterKey, 'nm-check-v1'),
    eventsKey: hkdfKey(masterKey, 'nm-events-v1'),
  };
}

export function encryptAesGcm(key, nonce, aad, plaintext) {
  const cipher = createCipheriv('aes-256-gcm', key, nonce);
  cipher.setAAD(Buffer.from(aad, 'utf8'));
  return Buffer.concat([cipher.update(plaintext), cipher.final(), cipher.getAuthTag()]);
}

export function decryptAesGcm(key, nonce, aad, ciphertextWithTag) {
  const ciphertext = ciphertextWithTag.subarray(0, -16);
  const tag = ciphertextWithTag.subarray(-16);
  const decipher = createDecipheriv('aes-256-gcm', key, nonce);
  decipher.setAAD(Buffer.from(aad, 'utf8'));
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]);
}

export function padPlaintext(bytes) {
  const bucket = PADDING_BUCKETS.find((size) => bytes.length <= size);
  if (bucket === undefined) throw new Error('plaintext too large');
  const padded = Buffer.alloc(bucket, 0x20);
  bytes.copy(padded);
  return padded;
}

export function unpadPlaintext(padded) {
  let end = padded.length;
  while (end > 0 && padded[end - 1] === 0x20) end -= 1;
  return padded.subarray(0, end);
}

export function buildEventNonce(prefix, seq) {
  const nonce = Buffer.alloc(12);
  prefix.copy(nonce, 0);
  nonce.writeBigUInt64BE(BigInt(seq), 4);
  return nonce;
}

export function eventAad(code, seq) {
  return `nm1|${code}|${seq}`;
}

export function createCheck(checkKey) {
  const nonce = randomBytes(12);
  const ct = encryptAesGcm(checkKey, nonce, CHECK_AAD, Buffer.from(CHECK_PLAINTEXT, 'utf8'));
  return b64u(Buffer.concat([nonce, ct]));
}

export function createRoomPayload(secret, { iterations = DEFAULT_ITERATIONS, ttlSeconds = 28800 } = {}) {
  const salt = randomBytes(16);
  const keys = deriveKeys(secret, salt, iterations);
  return {
    body: {
      kdf: { alg: KDF_ALG, iter: iterations },
      salt: b64u(salt),
      check: createCheck(keys.checkKey),
      ttlSeconds,
    },
    salt,
    ...keys,
  };
}

export function createEventEnvelope({ eventsKey, code, seq, prefix, notification }) {
  const plaintextJson = JSON.stringify({
    kind: notification.kind,
    id: notification.id,
    pkg: notification.pkg,
    app: notification.app,
    title: notification.title,
    text: notification.text,
    ts: notification.ts,
    hidden: notification.hidden === true,
  });
  const padded = padPlaintext(Buffer.from(plaintextJson, 'utf8'));
  const nonce = buildEventNonce(prefix, seq);
  const ct = encryptAesGcm(eventsKey, nonce, eventAad(code, seq), padded);
  return {
    envelope: {
      v: 1,
      seq,
      nonce: b64u(nonce),
      ct: b64u(ct),
    },
    plaintextJson,
  };
}

export function decryptEventEnvelope({ eventsKey, code, envelope }) {
  const nonce = fromB64u(envelope.nonce);
  const ct = fromB64u(envelope.ct);
  const padded = decryptAesGcm(eventsKey, nonce, eventAad(code, envelope.seq), ct);
  return JSON.parse(unpadPlaintext(padded).toString('utf8'));
}

export function verifyCheck(checkKey, checkWire) {
  const wire = fromB64u(checkWire);
  if (wire.length !== 39) return false;
  const nonce = wire.subarray(0, 12);
  const ct = wire.subarray(12);
  try {
    const plaintext = decryptAesGcm(checkKey, nonce, CHECK_AAD, ct);
    return plaintext.toString('utf8') === CHECK_PLAINTEXT;
  } catch {
    return false;
  }
}
