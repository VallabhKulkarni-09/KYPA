import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import {
  CODE_ALPHABET,
  codePrefix,
  displayCode,
  generateCode,
  isValidCode,
} from '../dist/codes.js';
import {
  decodeBase64Url,
  randomToken,
  safeEqualBase64Url,
} from '../dist/crypto.js';
import { isAllowedTtl, parseEventEnvelope } from '../dist/protocol.js';
import { SlidingWindowRateLimiter } from '../dist/rate-limit.js';

test('codes use the protocol alphabet and validate strictly', () => {
  for (let index = 0; index < 200; index += 1) {
    const code = generateCode();
    assert.equal(code.length, 8);
    assert.ok(isValidCode(code));
    for (const character of code) assert.ok(CODE_ALPHABET.includes(character));
    assert.equal(displayCode(code), `${code.slice(0, 4)}-${code.slice(4)}`);
  }
  assert.equal(codePrefix('K7M2Q9XD'), 'K7…');
  assert.equal(isValidCode('K7M2Q9XD'), true);
  assert.equal(isValidCode('K7M2-Q9X'), false);
  assert.equal(isValidCode('K7M2Q9X0'), false, '0 is not in the alphabet');
  assert.equal(isValidCode('k7m2q9xd'), false);
  assert.equal(isValidCode('K7M2Q9XDX'), false);
  assert.equal(isValidCode(null), false);
});

test('base64url decoding is canonical and length checked', () => {
  const bytes = randomBytes(32);
  const encoded = bytes.toString('base64url');
  assert.deepEqual(decodeBase64Url(encoded), bytes);
  assert.deepEqual(decodeBase64Url(encoded, 32), bytes);
  assert.equal(decodeBase64Url(encoded, 31), null);
  assert.equal(decodeBase64Url(`${encoded}=`), null, 'padding is rejected');
  assert.equal(decodeBase64Url(`${encoded}+`), null, 'standard base64 is rejected');
  assert.equal(decodeBase64Url('A'), null, 'impossible length is rejected');
  assert.equal(decodeBase64Url(42), null);

  assert.equal(randomToken(32).length, 43);
  const token = randomToken(32);
  assert.equal(safeEqualBase64Url(token, token), true);
  assert.equal(safeEqualBase64Url(token, randomToken(32)), false);
  assert.equal(safeEqualBase64Url(token, `${token.slice(0, -1)}A`), false);
  assert.equal(safeEqualBase64Url(token, undefined), false);
});

test('event envelopes are validated without decrypting', () => {
  const nonce = randomBytes(12).toString('base64url');
  const ct = randomBytes(32).toString('base64url');
  assert.deepEqual(parseEventEnvelope({ v: 1, seq: 1, nonce, ct }), { v: 1, seq: 1, nonce, ct });

  const invalid = [
    null,
    [],
    {},
    { v: 2, seq: 1, nonce, ct },
    { v: 1, seq: 0, nonce, ct },
    { v: 1, seq: 1.5, nonce, ct },
    { v: 1, seq: '1', nonce, ct },
    { v: 1, seq: 1, nonce: 'short', ct },
    { v: 1, seq: 1, nonce, ct: 'AA' },
    { v: 1, seq: 1, nonce, ct: `${ct}=` },
    { v: 1, seq: 1, nonce, ct: 42 },
  ];
  for (const value of invalid) assert.equal(parseEventEnvelope(value), null);
});

test('TTL values are restricted to the configured allow list', () => {
  const allowed = [3600, 28800, 86400];
  assert.equal(isAllowedTtl(undefined, allowed, 28800), 28800);
  assert.equal(isAllowedTtl(3600, allowed, 28800), 3600);
  assert.equal(isAllowedTtl(7200, allowed, 28800), null);
  assert.equal(isAllowedTtl('3600', allowed, 28800), null);
  assert.equal(isAllowedTtl(3600.5, allowed, 28800), null);
});

test('sliding-window rate limiter enforces the limit and recovers', () => {
  const limiter = new SlidingWindowRateLimiter();
  const rule = { limit: 2, windowMs: 100 };
  const start = 1_000_000;
  assert.equal(limiter.take('key', rule, start), true);
  assert.equal(limiter.take('key', rule, start + 10), true);
  assert.equal(limiter.take('key', rule, start + 20), false);
  assert.equal(limiter.take('other', rule, start + 20), true, 'keys are independent');
  assert.equal(limiter.take('key', rule, start + 101), true, 'old entries age out');
  limiter.prune(start + 500, 1000);
  assert.equal(limiter.take('key', rule, start + 500), true, 'pruned bucket starts clean');
});
