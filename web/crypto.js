// Browser crypto primitives for Notification Mirror v1.
// Plain ES module, no dependencies, WebCrypto only. See shared/protocol.md.

export const KDF_ALG = 'PBKDF2-HMAC-SHA256';
export const DEFAULT_ITERATIONS = 600000;
export const CHECK_PLAINTEXT = 'nm-check-v1';
export const HKDF_CHECK_INFO = 'nm-check-v1';
export const HKDF_EVENTS_INFO = 'nm-events-v1';
export const PADDING_BUCKETS = [256, 512, 1024, 2048, 4096, 8192];

export const HKDF_SALT = new Uint8Array(32);
export const CHECK_PLAINTEXT_BYTES = utf8Encode(CHECK_PLAINTEXT);
export const CHECK_AAD_BYTES = utf8Encode('nm1|check');

export function utf8Encode(value) {
  return new TextEncoder().encode(value);
}

export function utf8Decode(bytes) {
  return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
}

export function normalizeSecret(secret) {
  return secret.normalize('NFKC');
}

export function base64UrlEncode(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = '';
  const chunkSize = 0x8000;
  for (let offset = 0; offset < view.length; offset += chunkSize) {
    const chunk = view.subarray(offset, offset + chunkSize);
    binary += String.fromCharCode(...chunk);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/u, '');
}

export function base64UrlDecode(value) {
  if (typeof value !== 'string' || !/^[A-Za-z0-9_-]*$/u.test(value)) {
    throw new TypeError('invalid base64url value');
  }
  if (value.length % 4 === 1) {
    throw new TypeError('invalid base64url length');
  }
  const standard = value.replace(/-/g, '+').replace(/_/g, '/');
  const padded = standard + '='.repeat((4 - (standard.length % 4)) % 4);
  const binary = atob(padded);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i);
  return out;
}

export function concatBytes(...chunks) {
  const total = chunks.reduce((sum, chunk) => sum + chunk.length, 0);
  const out = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    out.set(chunk, offset);
    offset += chunk.length;
  }
  return out;
}

export async function deriveMasterKeyBytes(secret, salt, iterations = DEFAULT_ITERATIONS) {
  if (!Number.isSafeInteger(iterations) || iterations < 1) {
    throw new RangeError('invalid PBKDF2 iteration count');
  }
  if (!(salt instanceof Uint8Array) || salt.length !== 16) {
    throw new TypeError('salt must be 16 bytes');
  }
  const keyMaterial = await crypto.subtle.importKey(
    'raw',
    utf8Encode(normalizeSecret(secret)),
    'PBKDF2',
    false,
    ['deriveBits'],
  );
  const bits = await crypto.subtle.deriveBits(
    { name: 'PBKDF2', salt, iterations, hash: 'SHA-256' },
    keyMaterial,
    256,
  );
  return new Uint8Array(bits);
}

export async function hkdfSha256(ikm, info) {
  const key = await crypto.subtle.importKey('raw', ikm, 'HKDF', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits(
    { name: 'HKDF', hash: 'SHA-256', salt: HKDF_SALT, info: utf8Encode(info) },
    key,
    256,
  );
  return new Uint8Array(bits);
}

export async function deriveSubkeys(masterKeyBytes) {
  const [checkKey, eventsKey] = await Promise.all([
    hkdfSha256(masterKeyBytes, HKDF_CHECK_INFO),
    hkdfSha256(masterKeyBytes, HKDF_EVENTS_INFO),
  ]);
  return { checkKey, eventsKey };
}

export function importAesGcmKey(rawKey) {
  if (!(rawKey instanceof Uint8Array) || rawKey.length !== 32) {
    throw new TypeError('AES-256 key must be 32 bytes');
  }
  return crypto.subtle.importKey('raw', rawKey, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
}

export async function aesGcmEncrypt(key, nonce, aad, plaintext) {
  if (!(nonce instanceof Uint8Array) || nonce.length !== 12) {
    throw new TypeError('AES-GCM nonce must be 12 bytes');
  }
  const result = await crypto.subtle.encrypt(
    { name: 'AES-GCM', iv: nonce, additionalData: aad, tagLength: 128 },
    key,
    plaintext,
  );
  return new Uint8Array(result);
}

export async function aesGcmDecrypt(key, nonce, aad, ciphertextWithTag) {
  if (!(nonce instanceof Uint8Array) || nonce.length !== 12) {
    throw new TypeError('AES-GCM nonce must be 12 bytes');
  }
  if (!(ciphertextWithTag instanceof Uint8Array) || ciphertextWithTag.length < 16) {
    throw new TypeError('ciphertext must include a 16-byte tag');
  }
  const result = await crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: nonce, additionalData: aad, tagLength: 128 },
    key,
    ciphertextWithTag,
  );
  return new Uint8Array(result);
}

export function buildEventNonce(prefix, seq) {
  if (!(prefix instanceof Uint8Array) || prefix.length !== 4) {
    throw new TypeError('event prefix must be 4 bytes');
  }
  if (!Number.isSafeInteger(seq) || seq < 1) {
    throw new TypeError('seq must be a positive safe integer');
  }
  const nonce = new Uint8Array(12);
  nonce.set(prefix, 0);
  new DataView(nonce.buffer).setBigUint64(4, BigInt(seq), false);
  return nonce;
}

export function eventAad(code, seq) {
  return utf8Encode(`nm1|${code}|${seq}`);
}

export function padPlaintext(bytes) {
  const bucket = PADDING_BUCKETS.find((size) => bytes.length <= size);
  if (bucket === undefined) {
    throw new RangeError(`plaintext exceeds ${PADDING_BUCKETS.at(-1)} bytes`);
  }
  const out = new Uint8Array(bucket);
  out.fill(0x20);
  out.set(bytes, 0);
  return out;
}

export function unpadPlaintext(padded) {
  let end = padded.length;
  while (end > 0 && padded[end - 1] === 0x20) end -= 1;
  return padded.subarray(0, end);
}

export function parseCheckWire(wireBytes) {
  if (!(wireBytes instanceof Uint8Array) || wireBytes.length !== 39) {
    throw new TypeError('check wire value must be 39 bytes');
  }
  return {
    nonce: wireBytes.subarray(0, 12),
    ciphertext: wireBytes.subarray(12),
  };
}

export async function verifyCheck(checkKeyObject, wireBytes) {
  const { nonce, ciphertext } = parseCheckWire(wireBytes);
  let plaintext;
  try {
    plaintext = await aesGcmDecrypt(checkKeyObject, nonce, CHECK_AAD_BYTES, ciphertext);
  } catch {
    return false;
  }
  const expected = CHECK_PLAINTEXT_BYTES;
  if (plaintext.length !== expected.length) return false;
  let diff = 0;
  for (let i = 0; i < expected.length; i += 1) diff |= plaintext[i] ^ expected[i];
  return diff === 0;
}

export async function encryptEvent(eventsKey, { prefix, code, seq, paddedPlaintext }) {
  const nonce = buildEventNonce(prefix, seq);
  const aad = eventAad(code, seq);
  const ct = await aesGcmEncrypt(eventsKey, nonce, aad, paddedPlaintext);
  return { nonce, ct };
}

export async function decryptEvent(eventsKey, code, envelope) {
  if (!envelope || envelope.v !== 1 || !Number.isSafeInteger(envelope.seq) || envelope.seq < 1) {
    throw new Error('invalid event envelope');
  }
  const nonce = base64UrlDecode(envelope.nonce);
  const ct = base64UrlDecode(envelope.ct);
  const padded = await aesGcmDecrypt(eventsKey, nonce, eventAad(code, envelope.seq), ct);
  const jsonBytes = unpadPlaintext(padded);
  const value = JSON.parse(utf8Decode(jsonBytes));
  return { value, jsonBytes };
}
