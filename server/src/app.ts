import Fastify, { LogController, type FastifyInstance, type FastifyReply } from 'fastify';
import { readFile, stat } from 'node:fs/promises';
import { dirname, extname, normalize, resolve, sep } from 'node:path';
import type { Duplex } from 'node:stream';
import { isValidCode, codePrefix } from './codes.js';
import { decodeBase64Url, randomToken, safeEqualBase64Url } from './crypto.js';
import { createConfig, loadConfig, type ServerConfig } from './config.js';
import { isAllowedTtl, isRecord, type KdfParams } from './protocol.js';
import { SlidingWindowRateLimiter } from './rate-limit.js';
import { RoomStore } from './room-store.js';
import { WsHub, type HubLogger } from './ws-hub.js';

const MIME_TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

export interface BuiltApp {
  app: FastifyInstance;
  config: ServerConfig;
  store: RoomStore;
  hub: WsHub;
}

interface CreateRoomBody {
  kdf: KdfParams;
  salt: string;
  check: string;
  ttlSeconds: number;
}

function parseCreateRoomBody(body: unknown, config: ServerConfig): CreateRoomBody | null {
  if (!isRecord(body) || !isRecord(body.kdf)) return null;
  const alg = body.kdf.alg;
  const iter = body.kdf.iter;
  if (alg !== 'PBKDF2-HMAC-SHA256') return null;
  if (!Number.isSafeInteger(iter) || (iter as number) < config.minIterations || (iter as number) > config.maxIterations) {
    return null;
  }
  const salt = body.salt;
  const check = body.check;
  if (typeof salt !== 'string' || decodeBase64Url(salt, 16) === null) return null;
  if (typeof check !== 'string' || decodeBase64Url(check, 39) === null) return null;
  const ttlSeconds = isAllowedTtl(body.ttlSeconds, config.allowedTtlSeconds, config.defaultTtlSeconds);
  if (ttlSeconds === null) return null;
  return {
    kdf: { alg: 'PBKDF2-HMAC-SHA256', iter: iter as number },
    salt,
    check,
    ttlSeconds,
  };
}

function genericError(code: string, message: string): { error: { code: string; message: string } } {
  return { error: { code, message } };
}

function sendRateLimited(reply: FastifyReply): FastifyReply {
  return reply.code(429).send(genericError('rate_limited', 'Too many requests'));
}

function sendNotFound(reply: FastifyReply): FastifyReply {
  return reply.code(404).send(genericError('not_found', 'Room not found'));
}

function authorizationToken(header: string | undefined): string | null {
  if (typeof header !== 'string') return null;
  const match = /^Bearer ([A-Za-z0-9_-]+)$/.exec(header);
  return match?.[1] ?? null;
}

async function serveWebFile(reply: FastifyReply, webRoot: string, relativePath: string): Promise<FastifyReply> {
  const safeRelative = normalize(relativePath).replace(/^([/\\])+/u, '');
  const fullPath = resolve(webRoot, safeRelative);
  if (fullPath !== webRoot && !fullPath.startsWith(webRoot + sep)) {
    return reply.code(404).type('text/plain; charset=utf-8').send('Not found');
  }
  try {
    const info = await stat(fullPath);
    if (!info.isFile()) {
      return reply.code(404).type('text/plain; charset=utf-8').send('Not found');
    }
    const data = await readFile(fullPath);
    const type = MIME_TYPES[extname(fullPath).toLowerCase()] ?? 'application/octet-stream';
    return reply.type(type).send(data);
  } catch {
    return reply.code(404).type('text/plain; charset=utf-8').send('Not found');
  }
}

function cspHeader(config: ServerConfig): string {
  const connect = config.isProduction ? "connect-src 'self' wss:" : "connect-src 'self' ws: wss:";
  return [
    "default-src 'self'",
    "script-src 'self'",
    "style-src 'self'",
    connect,
    "img-src 'self' data:",
    "base-uri 'none'",
    "form-action 'self'",
    "frame-ancestors 'none'",
    "object-src 'none'",
  ].join('; ');
}

export async function buildApp(config: ServerConfig = loadConfig()): Promise<BuiltApp> {
  const app = Fastify({
    logger: config.logging ? { level: config.logLevel } : false,
    logController: new LogController({ disableRequestLogging: true }),
    trustProxy: config.trustProxy,
    bodyLimit: config.maxRequestBodyBytes,
  });

  const store = new RoomStore(config);
  const createRoomLimiter = new SlidingWindowRateLimiter();
  const getRoomLimiter = new SlidingWindowRateLimiter();
  const wsHelloLimiter = new SlidingWindowRateLimiter();
  const frameLimiter = new SlidingWindowRateLimiter();
  const hub = new WsHub(
    config,
    store,
    wsHelloLimiter,
    frameLimiter,
    config.logging ? (app.log as unknown as HubLogger) : undefined,
  );
  app.server.on('upgrade', (request, socket, head) => {
    hub.handleUpgrade(request, socket as Duplex, head);
  });
  hub.start();

  app.addHook('onSend', async (request, reply, payload) => {
    reply.header('X-Content-Type-Options', 'nosniff');
    reply.header('Referrer-Policy', 'no-referrer');
    reply.header('X-Frame-Options', 'DENY');
    reply.header('Content-Security-Policy', cspHeader(config));
    if (config.isProduction) {
      reply.header('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
    }
    if (request.url.startsWith('/api/') || request.url === '/health') {
      reply.header('Cache-Control', 'no-store');
    }
    return payload;
  });

  app.addHook('onClose', async () => {
    await hub.close();
  });

  app.get('/health', async () => ({ status: 'ok' }));

  app.post('/api/rooms', async (request, reply) => {
    if (!createRoomLimiter.take(`create:${request.ip}`, config.createRoomRateLimit)) {
      return sendRateLimited(reply);
    }
    const input = parseCreateRoomBody(request.body, config);
    if (!input) {
      return reply.code(400).send(genericError('invalid_request', 'Invalid room request'));
    }
    const hostToken = randomToken(32);
    const room = store.createRoom({
      hostToken,
      kdf: input.kdf,
      salt: input.salt,
      check: input.check,
      ttlSeconds: input.ttlSeconds,
    });
    app.log.info(
      { event: 'room_created', code: codePrefix(room.code), ttlSeconds: input.ttlSeconds },
      'room created',
    );
    return reply.code(201).send({
      code: room.code,
      hostToken: room.hostToken,
      expiresAt: room.expiresAt,
    });
  });

  app.get<{ Params: { code: string } }>('/api/rooms/:code', async (request, reply) => {
    if (!getRoomLimiter.take(`get:${request.ip}`, config.getRoomRateLimit)) {
      return sendRateLimited(reply);
    }
    const { code } = request.params;
    if (!isValidCode(code)) return sendNotFound(reply);
    const info = store.getInfo(code);
    if (!info) return sendNotFound(reply);
    return reply.send(info);
  });

  app.delete<{ Params: { code: string } }>('/api/rooms/:code', async (request, reply) => {
    if (!getRoomLimiter.take(`delete:${request.ip}`, config.getRoomRateLimit)) {
      return sendRateLimited(reply);
    }
    const { code } = request.params;
    if (!isValidCode(code)) return sendNotFound(reply);
    const room = store.get(code);
    if (!room) return sendNotFound(reply);
    if (room.expiresAt <= Date.now()) {
      store.close(room, 'expired');
      return sendNotFound(reply);
    }
    const token = authorizationToken(request.headers.authorization);
    if (!token || !safeEqualBase64Url(room.hostToken, token)) {
      return sendNotFound(reply);
    }
    store.deleteByCode(code);
    return reply.code(204).send();
  });

  app.get('/', async (_request, reply) => serveWebFile(reply, config.webRoot, 'index.html'));
  app.get<{ Params: { code: string } }>('/:code', async (request, reply) => {
    const { code } = request.params;
    if (isValidCode(code)) return serveWebFile(reply, config.webRoot, 'index.html');
    // Assets such as /app.js and /style.css also match this single segment.
    return serveWebFile(reply, config.webRoot, code);
  });
  app.get<{ Params: { '*': string } }>('/*', async (request, reply) => {
    const relative = request.params['*'];
    return serveWebFile(reply, config.webRoot, relative);
  });

  app.setNotFoundHandler((request, reply) => {
    if (request.url.startsWith('/api/')) return sendNotFound(reply);
    return reply.code(404).type('text/plain; charset=utf-8').send('Not found');
  });

  app.setErrorHandler((error, request, reply) => {
    const failure = error as { statusCode?: number; name?: string };
    const statusCode =
      failure.statusCode && failure.statusCode >= 400 && failure.statusCode < 600 ? failure.statusCode : 500;
    app.log.error({ event: 'request_error', error: failure.name ?? 'Error', statusCode }, 'request failed');
    if (statusCode === 429) return sendRateLimited(reply);
    if (statusCode === 413) return reply.code(413).send(genericError('too_large', 'Request too large'));
    return reply.code(statusCode).send(genericError('server_error', 'Request failed'));
  });

  return { app, config, store, hub };
}

export { createConfig };
