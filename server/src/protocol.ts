import { decodeBase64Url } from './crypto.js';

export const PROTOCOL_VERSION = 1;
export const WS_PATH = '/ws';

export interface EventEnvelope {
  v: 1;
  seq: number;
  nonce: string;
  ct: string;
}

export type ClosedReason = 'expired' | 'disconnected' | 'idle' | 'limit' | 'shutdown';

export interface KdfParams {
  alg: 'PBKDF2-HMAC-SHA256';
  iter: number;
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * Validate only envelope metadata. The server never decrypts or inspects the
 * plaintext notification fields.
 */
export function parseEventEnvelope(value: unknown): EventEnvelope | null {
  if (!isRecord(value)) return null;
  if (value.v !== PROTOCOL_VERSION) return null;
  if (!Number.isSafeInteger(value.seq) || (value.seq as number) < 1) return null;
  if (typeof value.nonce !== 'string' || decodeBase64Url(value.nonce, 12) === null) return null;
  if (typeof value.ct !== 'string') return null;
  const ct = decodeBase64Url(value.ct);
  if (!ct || ct.length < 16) return null;
  return {
    v: PROTOCOL_VERSION,
    seq: value.seq as number,
    nonce: value.nonce,
    ct: value.ct,
  };
}

export function isAllowedTtl(value: unknown, allowed: number[], fallback: number): number | null {
  if (value === undefined) return fallback;
  if (!Number.isSafeInteger(value)) return null;
  return allowed.includes(value as number) ? (value as number) : null;
}
