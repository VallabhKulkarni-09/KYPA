import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

export interface RateLimitRule {
  limit: number;
  windowMs: number;
}

export interface ServerConfig {
  host: string;
  port: number;
  logging: boolean;
  logLevel: string;
  isProduction: boolean;
  trustProxy: boolean | string;
  webRoot: string;
  maxViewers: number;
  allowedTtlSeconds: number[];
  defaultTtlSeconds: number;
  minIterations: number;
  maxIterations: number;
  maxFrameBytes: number;
  maxRequestBodyBytes: number;
  maxBufferedBytes: number;
  pairingWindowMs: number;
  phoneGraceMs: number;
  idleTimeoutMs: number;
  bufferMaxFrames: number;
  bufferMaxAgeMs: number;
  sweepIntervalMs: number;
  helloTimeoutMs: number;
  createRoomRateLimit: RateLimitRule;
  getRoomRateLimit: RateLimitRule;
  wsHelloRateLimit: RateLimitRule;
  frameRateLimit: RateLimitRule;
}

const HERE = dirname(fileURLToPath(import.meta.url));

export const DEFAULT_CONFIG: ServerConfig = {
  host: '0.0.0.0',
  port: 8080,
  logging: true,
  logLevel: 'info',
  isProduction: false,
  trustProxy: false,
  // dist/config.js -> server/dist -> ../../web
  webRoot: resolve(HERE, '../../web'),
  maxViewers: 3,
  allowedTtlSeconds: [3600, 28800, 86400],
  defaultTtlSeconds: 28800,
  minIterations: 100_000,
  maxIterations: 2_000_000,
  maxFrameBytes: 16 * 1024,
  maxRequestBodyBytes: 16 * 1024,
  maxBufferedBytes: 512 * 1024,
  pairingWindowMs: 10 * 60 * 1000,
  phoneGraceMs: 2 * 60 * 1000,
  idleTimeoutMs: 30 * 60 * 1000,
  bufferMaxFrames: 50,
  bufferMaxAgeMs: 10 * 60 * 1000,
  sweepIntervalMs: 30_000,
  helloTimeoutMs: 10_000,
  createRoomRateLimit: { limit: 10, windowMs: 10 * 60 * 1000 },
  getRoomRateLimit: { limit: 120, windowMs: 60 * 1000 },
  wsHelloRateLimit: { limit: 60, windowMs: 60 * 1000 },
  frameRateLimit: { limit: 120, windowMs: 1000 },
};

function envBoolean(value: string | undefined, fallback: boolean): boolean {
  if (value === undefined) return fallback;
  return value === '1' || value.toLowerCase() === 'true';
}

function envInt(value: string | undefined, fallback: number): number {
  if (value === undefined) return fallback;
  const parsed = Number.parseInt(value, 10);
  return Number.isSafeInteger(parsed) ? parsed : fallback;
}

export function createConfig(overrides: Partial<ServerConfig> = {}): ServerConfig {
  return { ...DEFAULT_CONFIG, ...overrides };
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  return createConfig({
    host: env.HOST ?? DEFAULT_CONFIG.host,
    port: envInt(env.PORT, DEFAULT_CONFIG.port),
    logging: envBoolean(env.LOGGING, DEFAULT_CONFIG.logging),
    logLevel: env.LOG_LEVEL ?? DEFAULT_CONFIG.logLevel,
    isProduction: env.NODE_ENV === 'production',
    trustProxy:
      env.TRUST_PROXY === undefined
        ? DEFAULT_CONFIG.trustProxy
        : env.TRUST_PROXY === 'true' || env.TRUST_PROXY === 'loopback'
          ? env.TRUST_PROXY === 'loopback'
            ? 'loopback'
            : true
          : false,
  });
}
