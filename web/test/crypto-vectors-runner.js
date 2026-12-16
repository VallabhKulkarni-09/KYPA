import {
  CHECK_AAD_BYTES,
  CHECK_PLAINTEXT_BYTES,
  DEFAULT_ITERATIONS,
  HKDF_CHECK_INFO,
  HKDF_EVENTS_INFO,
  PADDING_BUCKETS,
  aesGcmDecrypt,
  aesGcmEncrypt,
  base64UrlDecode,
  base64UrlEncode,
  buildEventNonce,
  concatBytes,
  deriveMasterKeyBytes,
  deriveSubkeys,
  eventAad,
  importAesGcmKey,
  normalizeSecret,
  padPlaintext,
  parseCheckWire,
  unpadPlaintext,
  utf8Decode,
  utf8Encode,
  verifyCheck,
} from '../crypto.js';

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function assertBytesEqual(actual, expected, message) {
  assert(actual instanceof Uint8Array, `${message}: actual is not bytes`);
  assert(actual.length === expected.length, `${message}: length ${actual.length} != ${expected.length}`);
  for (let i = 0; i < actual.length; i += 1) {
    if (actual[i] !== expected[i]) {
      throw new Error(`${message}: byte ${i} differs (${actual[i]} != ${expected[i]})`);
    }
  }
}

function assertStringEqual(actual, expected, message) {
  assert(actual === expected, `${message}: ${JSON.stringify(actual)} != ${JSON.stringify(expected)}`);
}

function assertJsonEqual(actual, expected, message) {
  assertStringEqual(JSON.stringify(actual), JSON.stringify(expected), message);
}

export async function runCryptoVectorTests(vectorsFile) {
  assert(vectorsFile.format === 1, 'unsupported vector format');
  assert(vectorsFile.protocolVersion === 1, 'unexpected protocol version');
  assertStringEqual(vectorsFile.kdf.alg, 'PBKDF2-HMAC-SHA256', 'kdf alg');
  assert(vectorsFile.kdf.defaultIterations === DEFAULT_ITERATIONS, 'default iterations mismatch');
  assertStringEqual(vectorsFile.hkdf.alg, 'HKDF-SHA256', 'hkdf alg');
  assertStringEqual(vectorsFile.hkdf.checkInfo, HKDF_CHECK_INFO, 'check info');
  assertStringEqual(vectorsFile.hkdf.eventsInfo, HKDF_EVENTS_INFO, 'events info');
  assertStringEqual(vectorsFile.aesGcm.alg, 'AES-256-GCM', 'aes alg');
  assertStringEqual(vectorsFile.check.aad, 'nm1|check', 'check aad');
  assertStringEqual(
    vectorsFile.event.paddingBuckets.join(','),
    PADDING_BUCKETS.join(','),
    'padding buckets',
  );
  assertBytesEqual(base64UrlDecode(vectorsFile.hkdf.salt), new Uint8Array(32), 'hkdf salt');

  let eventCount = 0;

  for (const vector of vectorsFile.vectors) {
    const label = `vector ${vector.name}`;
    assertStringEqual(normalizeSecret(vector.secret), vector.normalizedSecret, `${label}: NFKC`);
    assert(vector.iterations === vectorsFile.kdf.defaultIterations, `${label}: iterations`);

    const salt = base64UrlDecode(vector.salt);
    assert(salt.length === 16, `${label}: salt length`);
    const masterKey = await deriveMasterKeyBytes(vector.secret, salt, vector.iterations);
    assertStringEqual(base64UrlEncode(masterKey), vector.masterKey, `${label}: masterKey`);

    const { checkKey, eventsKey } = await deriveSubkeys(masterKey);
    assert(checkKey.length === 32 && eventsKey.length === 32, `${label}: subkey length`);
    assertStringEqual(base64UrlEncode(checkKey), vector.checkKey, `${label}: checkKey`);
    assertStringEqual(base64UrlEncode(eventsKey), vector.eventsKey, `${label}: eventsKey`);

    const checkNonce = base64UrlDecode(vector.check.nonce);
    const checkCt = base64UrlDecode(vector.check.ct);
    const checkWire = base64UrlDecode(vector.check.wire);
    assert(checkNonce.length === 12, `${label}: check nonce length`);
    assert(checkCt.length === CHECK_PLAINTEXT_BYTES.length + 16, `${label}: check ct length`);
    assert(checkWire.length === 39, `${label}: check wire length`);
    assertBytesEqual(checkWire, concatBytes(checkNonce, checkCt), `${label}: check wire`);
    assertBytesEqual(concatBytes(parseCheckWire(checkWire).nonce, parseCheckWire(checkWire).ciphertext), checkWire, `${label}: parse check wire`);

    const checkKeyObj = await importAesGcmKey(checkKey);
    const checkEncrypted = await aesGcmEncrypt(checkKeyObj, checkNonce, CHECK_AAD_BYTES, CHECK_PLAINTEXT_BYTES);
    assertStringEqual(base64UrlEncode(checkEncrypted), vector.check.ct, `${label}: check ct`);

    const checkDecrypted = await aesGcmDecrypt(checkKeyObj, checkNonce, CHECK_AAD_BYTES, checkCt);
    assertBytesEqual(checkDecrypted, CHECK_PLAINTEXT_BYTES, `${label}: check decrypt`);
    assert(await verifyCheck(checkKeyObj, checkWire), `${label}: verifyCheck`);

    const eventsKeyObj = await importAesGcmKey(eventsKey);
    for (const event of vector.events) {
      eventCount += 1;
      const eLabel = `${label} event ${event.name}`;
      const prefix = base64UrlDecode(event.prefix);
      assert(prefix.length === 4, `${eLabel}: prefix length`);
      const nonce = base64UrlDecode(event.nonce);
      assertBytesEqual(nonce, buildEventNonce(prefix, event.seq), `${eLabel}: nonce`);
      assertStringEqual(event.aad, `nm1|${event.code}|${event.seq}`, `${eLabel}: aad string`);
      assertBytesEqual(eventAad(event.code, event.seq), utf8Encode(event.aad), `${eLabel}: aad bytes`);

      const paddedPlaintext = base64UrlDecode(event.plaintext);
      const jsonBytes = utf8Encode(event.plaintextJson);
      assertBytesEqual(paddedPlaintext, padPlaintext(jsonBytes), `${eLabel}: padding`);
      assertBytesEqual(unpadPlaintext(paddedPlaintext), jsonBytes, `${eLabel}: unpadding`);
      assertJsonEqual(JSON.parse(utf8Decode(unpadPlaintext(paddedPlaintext))), JSON.parse(event.plaintextJson), `${eLabel}: plaintext JSON`);

      const encrypted = await aesGcmEncrypt(eventsKeyObj, nonce, eventAad(event.code, event.seq), paddedPlaintext);
      assertStringEqual(base64UrlEncode(encrypted), event.ct, `${eLabel}: ct`);

      const decrypted = await aesGcmDecrypt(eventsKeyObj, nonce, eventAad(event.code, event.seq), base64UrlDecode(event.ct));
      assertBytesEqual(decrypted, paddedPlaintext, `${eLabel}: decrypt`);
    }
  }

  return { vectors: vectorsFile.vectors.length, events: eventCount };
}
