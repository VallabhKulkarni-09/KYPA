#!/usr/bin/env node
// Generates shared/crypto-vectors.json using only Node's built-in crypto.
// Deterministic fixtures: all salts/prefixes/nonces here are public test data.
// Usage:
//   node shared/tools/generate-vectors.mjs          # write the vector file
//   node shared/tools/generate-vectors.mjs --check  # fail if file is out of date

import { createCipheriv, createDecipheriv, createHash, hkdfSync, pbkdf2Sync } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const OUT = resolve(HERE, '../crypto-vectors.json');
const CHECK_ONLY = process.argv.includes('--check');

const KDF_ALG = 'PBKDF2-HMAC-SHA256';
const DEFAULT_ITERATIONS = 600000;
const HKDF_CHECK_INFO = 'nm-check-v1';
const HKDF_EVENTS_INFO = 'nm-events-v1';
const CHECK_PLAINTEXT = 'nm-check-v1';
const CHECK_AAD = 'nm1|check';
const PADDING_BUCKETS = [256, 512, 1024, 2048, 4096, 8192];
const HKDF_SALT = Buffer.alloc(32, 0);

function b64u(buffer) {
  return Buffer.from(buffer).toString('base64url');
}

function deterministicBytes(label, length) {
  const digest = createHash('sha256').update(`nm-test-vector/${label}`, 'utf8').digest();
  return Buffer.from(digest.subarray(0, length));
}

function normalizeSecret(secret) {
  return secret.normalize('NFKC');
}

function deriveMasterKey(secret, salt, iterations) {
  const normalized = Buffer.from(normalizeSecret(secret), 'utf8');
  return pbkdf2Sync(normalized, salt, iterations, 32, 'sha256');
}

function hkdfKey(masterKey, info) {
  return Buffer.from(hkdfSync('sha256', masterKey, HKDF_SALT, Buffer.from(info, 'utf8'), 32));
}

function aesGcmEncrypt(key, nonce, aad, plaintext) {
  const cipher = createCipheriv('aes-256-gcm', key, nonce);
  cipher.setAAD(Buffer.from(aad, 'utf8'));
  const ct = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  return Buffer.concat([ct, cipher.getAuthTag()]);
}

function aesGcmDecrypt(key, nonce, aad, ciphertextWithTag) {
  const tag = ciphertextWithTag.subarray(ciphertextWithTag.length - 16);
  const ciphertext = ciphertextWithTag.subarray(0, ciphertextWithTag.length - 16);
  const decipher = createDecipheriv('aes-256-gcm', key, nonce);
  decipher.setAAD(Buffer.from(aad, 'utf8'));
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ciphertext), decipher.final()]);
}

function padPlaintext(bytes) {
  const bucket = PADDING_BUCKETS.find((size) => bytes.length <= size);
  if (bucket === undefined) {
    throw new Error(`plaintext is ${bytes.length} bytes, exceeds max bucket ${PADDING_BUCKETS.at(-1)}`);
  }
  const out = Buffer.alloc(bucket, 0x20);
  bytes.copy(out);
  return out;
}

function eventNonce(prefix, seq) {
  const nonce = Buffer.alloc(12);
  prefix.copy(nonce, 0);
  nonce.writeBigUInt64BE(BigInt(seq), 4);
  return nonce;
}

function eventAad(code, seq) {
  return `nm1|${code}|${seq}`;
}

function makeEvent({ name, code, prefix, eventsKey, event }) {
  const plaintextJson = JSON.stringify({
    kind: event.kind,
    id: event.id,
    pkg: event.pkg,
    app: event.app,
    title: event.title,
    text: event.text,
    ts: event.ts,
    hidden: event.hidden,
  });
  const unpadded = Buffer.from(plaintextJson, 'utf8');
  const plaintext = padPlaintext(unpadded);
  const nonce = eventNonce(prefix, event.seq);
  const aad = eventAad(code, event.seq);
  const ct = aesGcmEncrypt(eventsKey, nonce, aad, plaintext);
  return {
    name,
    code,
    prefix: b64u(prefix),
    seq: event.seq,
    nonce: b64u(nonce),
    aad,
    plaintextJson,
    plaintext: b64u(plaintext),
    ct: b64u(ct),
  };
}

function makeVector({ name, secret, code, events }) {
  const salt = deterministicBytes(`${name}-salt`, 16);
  const prefix = deterministicBytes(`${name}-prefix`, 4);
  const checkNonce = deterministicBytes(`${name}-check-nonce`, 12);

  const normalizedSecret = normalizeSecret(secret);
  const masterKey = deriveMasterKey(secret, salt, DEFAULT_ITERATIONS);
  const checkKey = hkdfKey(masterKey, HKDF_CHECK_INFO);
  const eventsKey = hkdfKey(masterKey, HKDF_EVENTS_INFO);

  const checkCt = aesGcmEncrypt(
    checkKey,
    checkNonce,
    CHECK_AAD,
    Buffer.from(CHECK_PLAINTEXT, 'utf8'),
  );
  const checkWire = Buffer.concat([checkNonce, checkCt]);

  // Self-check the check value round-trip.
  const checkDecrypted = aesGcmDecrypt(checkKey, checkNonce, CHECK_AAD, checkCt);
  if (checkDecrypted.toString('utf8') !== CHECK_PLAINTEXT) {
    throw new Error('check decryption sanity check failed');
  }

  const vectorEvents = events.map((event) => {
    const env = makeEvent({ name: event.name, code, prefix, eventsKey, event });
    // Self-check event round-trip.
    const ct = Buffer.from(env.ct, 'base64url');
    const nonce = Buffer.from(env.nonce, 'base64url');
    const dec = aesGcmDecrypt(eventsKey, nonce, env.aad, ct);
    if (b64u(dec) !== env.plaintext) {
      throw new Error(`event ${env.name} decryption sanity check failed`);
    }
    return env;
  });

  return {
    name,
    secret,
    normalizedSecret,
    salt: b64u(salt),
    iterations: DEFAULT_ITERATIONS,
    masterKey: b64u(masterKey),
    checkKey: b64u(checkKey),
    eventsKey: b64u(eventsKey),
    check: {
      nonce: b64u(checkNonce),
      ct: b64u(checkCt),
      wire: b64u(checkWire),
    },
    events: vectorEvents,
  };
}

const standardEvents = [
  {
    name: 'posted-seq1',
    seq: 1,
    kind: 'posted',
    id: '0|com.example.chat|42|null|10001',
    pkg: 'com.example.chat',
    app: 'Example Chat',
    title: 'Alice',
    text: 'Are we still on for lunch?',
    ts: 1765800000000,
    hidden: false,
  },
  {
    name: 'updated-seq2',
    seq: 2,
    kind: 'updated',
    id: '0|com.example.chat|42|null|10001',
    pkg: 'com.example.chat',
    app: 'Example Chat',
    title: 'Alice',
    text: 'Are we still on for lunch at 12:30?',
    ts: 1765800005000,
    hidden: false,
  },
  {
    name: 'removed-seq3',
    seq: 3,
    kind: 'removed',
    id: '0|com.example.chat|42|null|10001',
    pkg: 'com.example.chat',
    app: 'Example Chat',
    title: '',
    text: '',
    ts: 1765800010000,
    hidden: false,
  },
  {
    name: 'hidden-seq1042',
    seq: 1042,
    kind: 'posted',
    id: '0|com.example.bank|7|null|10002',
    pkg: 'com.example.bank',
    app: 'Example Bank',
    title: '',
    text: '',
    ts: 1765800100000,
    hidden: true,
  },
];

const unicodeEvents = [
  {
    name: 'unicode-posted-seq7',
    seq: 7,
    kind: 'posted',
    id: '0|com.example.notes|9|null|10003',
    pkg: 'com.example.notes',
    app: 'Notes 📝',
    title: 'Café ☕',
    text: 'ﬁle １２３ — こんにちは',
    ts: 1765800200000,
    hidden: false,
  },
];

const vectorsFile = {
  format: 1,
  protocolVersion: 1,
  description:
    'Public Notification Mirror v1 crypto test vectors. Deterministic fixture bytes only; never use these salts, prefixes or nonces in real sessions.',
  kdf: {
    alg: KDF_ALG,
    defaultIterations: DEFAULT_ITERATIONS,
    minIterations: 100000,
    maxIterations: 2000000,
    saltBytes: 16,
    masterKeyBytes: 32,
  },
  hkdf: {
    alg: 'HKDF-SHA256',
    salt: b64u(HKDF_SALT),
    checkInfo: HKDF_CHECK_INFO,
    eventsInfo: HKDF_EVENTS_INFO,
    keyBytes: 32,
  },
  aesGcm: {
    alg: 'AES-256-GCM',
    keyBytes: 32,
    nonceBytes: 12,
    tagBytes: 16,
  },
  check: {
    plaintext: CHECK_PLAINTEXT,
    aad: CHECK_AAD,
    nonceBytes: 12,
    wireBytes: 39,
  },
  event: {
    aadPrefix: 'nm1',
    noncePrefixBytes: 4,
    counterBytes: 8,
    paddingBuckets: PADDING_BUCKETS,
  },
  vectors: [
    makeVector({
      name: 'standard',
      secret: 'correct horse battery staple',
      code: 'K7M2Q9XD',
      events: standardEvents,
    }),
    makeVector({
      name: 'unicode-nfkc',
      secret: 'ﬁle cafe\u0301 \uFF11\uFF12\uFF13 \u{1F510}',
      code: 'H4T8W3NP',
      events: unicodeEvents,
    }),
  ],
};

const output = `${JSON.stringify(vectorsFile, null, 2)}\n`;

if (CHECK_ONLY) {
  let existing;
  try {
    existing = readFileSync(OUT, 'utf8');
  } catch {
    console.error(`Vector file missing: ${OUT}`);
    process.exit(1);
  }
  if (existing !== output) {
    console.error('shared/crypto-vectors.json is out of date; run node shared/tools/generate-vectors.mjs');
    process.exit(1);
  }
  console.log('shared/crypto-vectors.json matches the reference generator');
} else {
  writeFileSync(OUT, output, 'utf8');
  console.log(`Wrote ${OUT} (${vectorsFile.vectors.length} vectors)`);
}
