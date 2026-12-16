import { randomBytes, timingSafeEqual } from 'node:crypto';

const BASE64URL_RE = /^[A-Za-z0-9_-]*$/;

/** Decode canonical unpadded base64url, optionally enforcing decoded length. */
export function decodeBase64Url(value: unknown, expectedLength?: number): Buffer | null {
  if (typeof value !== 'string' || !BASE64URL_RE.test(value) || value.length % 4 === 1) {
    return null;
  }
  const decoded = Buffer.from(value, 'base64url');
  if (expectedLength !== undefined && decoded.length !== expectedLength) return null;
  // Reject non-canonical encodings that decode to the same bytes but are not
  // the exact encoding produced by base64url without padding.
  if (decoded.toString('base64url') !== value) return null;
  return decoded;
}

export function randomToken(bytes = 32): string {
  return randomBytes(bytes).toString('base64url');
}

export function safeEqualBase64Url(expected: string, actual: unknown): boolean {
  if (typeof actual !== 'string') return false;
  const expectedBytes = decodeBase64Url(expected);
  const actualBytes = decodeBase64Url(actual);
  if (!expectedBytes || !actualBytes || expectedBytes.length !== actualBytes.length) {
    return false;
  }
  return timingSafeEqual(expectedBytes, actualBytes);
}
