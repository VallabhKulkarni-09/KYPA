import { randomInt } from 'node:crypto';

export const CODE_ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
export const CODE_LENGTH = 8;

/** Cryptographically secure, unambiguous 8-character room code. */
export function generateCode(): string {
  let code = '';
  for (let i = 0; i < CODE_LENGTH; i += 1) {
    code += CODE_ALPHABET[randomInt(0, CODE_ALPHABET.length)];
  }
  return code;
}

export function isValidCode(value: unknown): value is string {
  if (typeof value !== 'string' || value.length !== CODE_LENGTH) return false;
  for (const character of value) {
    if (!CODE_ALPHABET.includes(character)) return false;
  }
  return true;
}

/** Display form used by the phone UI: XXXX-XXXX. Wire form has no hyphen. */
export function displayCode(code: string): string {
  return `${code.slice(0, 4)}-${code.slice(4)}`;
}

/** Logging helper: never log a full code. */
export function codePrefix(code: string): string {
  return `${code.slice(0, 2)}…`;
}
