import type { IncomingMessage } from 'node:http';
import type { Duplex } from 'node:stream';
import { WebSocket, WebSocketServer } from 'ws';
import type { ServerConfig } from './config.js';
import { codePrefix, isValidCode } from './codes.js';
import { safeEqualBase64Url } from './crypto.js';
import {
  PROTOCOL_VERSION,
  WS_PATH,
  isRecord,
  parseEventEnvelope,
  type ClosedReason,
  type EventEnvelope,
} from './protocol.js';
import type { SlidingWindowRateLimiter } from './rate-limit.js';
import type { Room, RoomStore } from './room-store.js';

export interface HubLogger {
  info(fields: Record<string, unknown>, message?: string): void;
  warn(fields: Record<string, unknown>, message?: string): void;
  error(fields: Record<string, unknown>, message?: string): void;
  debug(fields: Record<string, unknown>, message?: string): void;
}

interface ClientContext {
  role: 'host' | 'viewer';
  room: Room;
}

interface ClientIpRequest {
  socket: { remoteAddress?: string | undefined };
  headers: IncomingMessage['headers'];
}

function isLoopback(address: string | undefined): boolean {
  return address === '127.0.0.1' || address === '::1' || address === '::ffff:127.0.0.1';
}

function clientIp(request: ClientIpRequest, config: ServerConfig): string {
  const remote = request.socket.remoteAddress;
  const trusted = config.trustProxy === true || (config.trustProxy === 'loopback' && isLoopback(remote));
  if (trusted) {
    const forwarded = request.headers['x-forwarded-for'];
    const first = Array.isArray(forwarded) ? forwarded[0] : forwarded;
    if (typeof first === 'string' && first.length > 0) return first.split(',')[0]!.trim();
  }
  return remote ?? 'unknown';
}

export class WsHub {
  private readonly wss: WebSocketServer;
  private readonly sockets = new Set<WebSocket>();
  private readonly alive = new WeakMap<WebSocket, boolean>();
  private sweepTimer: NodeJS.Timeout | null = null;
  private heartbeatTimer: NodeJS.Timeout | null = null;

  constructor(
    private readonly config: ServerConfig,
    private readonly rooms: RoomStore,
    private readonly helloLimiter: SlidingWindowRateLimiter,
    private readonly frameLimiter: SlidingWindowRateLimiter,
    private readonly logger?: HubLogger,
  ) {
    this.wss = new WebSocketServer({
      noServer: true,
      maxPayload: config.maxFrameBytes,
      perMessageDeflate: false,
      clientTracking: true,
    });
    this.wss.on('connection', (ws, request) => this.handleConnection(ws, request));
    this.rooms.setOnClosed((room, reason) => this.notifyRoomClosed(room, reason));
  }

  start(): void {
    if (this.sweepTimer === null) {
      this.sweepTimer = setInterval(() => this.sweep(), this.config.sweepIntervalMs);
      this.sweepTimer.unref();
    }
    if (this.heartbeatTimer === null) {
      const interval = Math.max(1000, this.config.sweepIntervalMs);
      this.heartbeatTimer = setInterval(() => this.heartbeat(), interval);
      this.heartbeatTimer.unref();
    }
  }

  handleUpgrade(request: IncomingMessage, socket: Duplex, head: Buffer): void {
    let pathname: string;
    try {
      pathname = new URL(request.url ?? '/', 'http://localhost').pathname;
    } catch {
      socket.destroy();
      return;
    }
    if (pathname !== WS_PATH) {
      socket.destroy();
      return;
    }
    this.wss.handleUpgrade(request, socket, head, (ws) => {
      this.wss.emit('connection', ws, request);
    });
  }

  async close(): Promise<void> {
    if (this.sweepTimer) clearInterval(this.sweepTimer);
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    this.sweepTimer = null;
    this.heartbeatTimer = null;
    for (const room of this.rooms.allRooms()) {
      this.rooms.close(room, 'shutdown');
    }
    for (const ws of this.sockets) {
      try {
        ws.close(1001, 'shutdown');
      } catch {
        ws.terminate();
      }
    }
    await new Promise<void>((resolve) => {
      this.wss.close(() => resolve());
    });
  }

  private handleConnection(ws: WebSocket, request: IncomingMessage): void {
    const ip = clientIp(request, this.config);
    this.sockets.add(ws);
    this.alive.set(ws, true);
    let context: ClientContext | null = null;
    let helloTimer: NodeJS.Timeout | null = setTimeout(() => {
      this.sendError(ws, 'not_hello', 'hello required');
      ws.close(1008, 'hello timeout');
    }, this.config.helloTimeoutMs);
    helloTimer.unref();

    ws.on('pong', () => {
      this.alive.set(ws, true);
    });

    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        this.sendError(ws, 'bad_message', 'text frames only');
        ws.close(1008, 'binary frame');
        return;
      }
      const text = data.toString();
      if (Buffer.byteLength(text, 'utf8') > this.config.maxFrameBytes) {
        this.sendError(ws, 'frame_too_large', 'frame too large');
        ws.close(1009, 'frame too large');
        return;
      }
      let message: unknown;
      try {
        message = JSON.parse(text);
      } catch {
        this.sendError(ws, 'bad_message', 'invalid JSON');
        return;
      }
      if (!isRecord(message) || typeof message.type !== 'string') {
        this.sendError(ws, 'bad_message', 'invalid message');
        return;
      }

      if (!context) {
        if (message.type !== 'hello') {
          this.sendError(ws, 'not_hello', 'hello required first');
          ws.close(1008, 'hello required');
          return;
        }
        const newContext = this.handleHello(ws, message, ip);
        if (newContext) {
          context = newContext;
          if (helloTimer) {
            clearTimeout(helloTimer);
            helloTimer = null;
          }
        }
        return;
      }

      this.handleClientMessage(ws, context, message);
    });

    ws.on('close', () => {
      if (helloTimer) {
        clearTimeout(helloTimer);
        helloTimer = null;
      }
      this.sockets.delete(ws);
      if (!context) return;
      const { room, role } = context;
      if (room.closed) return;

      if (role === 'host') {
        if (room.phone !== ws) return;
        room.phone = null;
        this.rooms.touch(room);
        this.schedulePhoneOfflineClose(room);
        this.broadcastPresence(room);
        this.log('info', { event: 'phone_offline', code: codePrefix(room.code) }, 'phone offline');
      } else {
        room.viewers.delete(ws);
        this.rooms.touch(room);
        this.broadcastPresence(room);
        this.log('info', { event: 'viewer_left', code: codePrefix(room.code), viewers: room.viewers.size }, 'viewer left');
      }
    });

    ws.on('error', (error) => {
      this.log('debug', { event: 'ws_error', codePrefix: undefined, message: error.message }, 'websocket error');
    });
  }

  private handleHello(ws: WebSocket, message: Record<string, unknown>, ip: string): ClientContext | null {
    if (!this.helloLimiter.take(`hello:${ip}`, this.config.wsHelloRateLimit)) {
      this.sendError(ws, 'rate_limited', 'Too many connection attempts');
      ws.close(1008, 'rate limited');
      return null;
    }
    const role = message.role;
    const code = message.code;
    if (role !== 'host' && role !== 'viewer') {
      this.sendError(ws, 'invalid_role', 'role must be host or viewer');
      ws.close(1008, 'invalid role');
      return null;
    }
    if (!isValidCode(code)) {
      this.sendError(ws, 'invalid_code', 'Invalid or expired room');
      ws.close(1008, 'invalid code');
      return null;
    }
    const room = this.rooms.get(code);
    if (!room || room.expiresAt <= Date.now()) {
      if (room) this.rooms.close(room, 'expired');
      this.sendError(ws, 'invalid_code', 'Invalid or expired room');
      ws.close(1008, 'invalid code');
      return null;
    }

    if (role === 'host') {
      if (!safeEqualBase64Url(room.hostToken, message.hostToken)) {
        this.sendError(ws, 'unauthorized', 'Invalid host token');
        ws.close(1008, 'unauthorized');
        return null;
      }
      const oldPhone = room.phone;
      room.phone = ws;
      if (room.phoneOfflineTimer) {
        clearTimeout(room.phoneOfflineTimer);
        room.phoneOfflineTimer = null;
      }
      this.rooms.touch(room);
      const context: ClientContext = { role: 'host', room };
      this.send(ws, {
        type: 'ready',
        role: 'host',
        code: room.code,
        viewers: room.viewers.size,
        phoneOnline: true,
      });
      this.broadcastPresence(room);
      if (oldPhone && oldPhone !== ws) {
        this.sendError(oldPhone, 'replaced', 'Replaced by a new host connection');
        oldPhone.close(4000, 'replaced');
      }
      this.log('info', { event: 'phone_online', code: codePrefix(room.code) }, 'phone online');
      return context;
    }

    if (room.viewers.size >= this.config.maxViewers) {
      this.sendError(ws, 'viewer_limit', 'Too many viewers');
      ws.close(4000, 'viewer limit');
      return null;
    }
    room.viewers.add(ws);
    if (room.firstViewerAt === null) room.firstViewerAt = Date.now();
    this.rooms.touch(room);
    const context: ClientContext = { role: 'viewer', room };
    this.send(ws, {
      type: 'ready',
      role: 'viewer',
      code: room.code,
      viewers: room.viewers.size,
      phoneOnline: room.phone !== null,
    });
    for (const envelope of this.rooms.bufferedEvents(room)) {
      this.send(ws, { type: 'event', envelope });
    }
    this.broadcastPresence(room);
    this.log(
      'info',
      { event: 'viewer_joined', code: codePrefix(room.code), viewers: room.viewers.size },
      'viewer joined',
    );
    return context;
  }

  private handleClientMessage(ws: WebSocket, context: ClientContext, message: Record<string, unknown>): void {
    const { room, role } = context;
    if (room.closed) return;
    switch (message.type) {
      case 'ping':
        this.send(ws, { type: 'pong' });
        this.rooms.touch(room);
        return;
      case 'pong':
        return;
      case 'event': {
        if (role !== 'host') {
          this.sendError(ws, 'unauthorized', 'Only the phone can send events');
          return;
        }
        if (!this.frameLimiter.take(`frames:${room.code}`, this.config.frameRateLimit)) {
          this.sendError(ws, 'rate_limited', 'Too many events');
          return;
        }
        const envelope = parseEventEnvelope(message.envelope);
        if (!envelope) {
          this.sendError(ws, 'bad_message', 'Invalid event envelope');
          ws.close(1008, 'invalid envelope');
          return;
        }
        this.rooms.bufferEvent(room, envelope);
        this.rooms.touch(room);
        this.broadcastEvent(room, envelope);
        return;
      }
      default:
        this.sendError(ws, 'unknown_type', 'Unknown message type');
    }
  }

  private broadcastEvent(room: Room, envelope: EventEnvelope): void {
    for (const viewer of room.viewers) {
      this.send(viewer, { type: 'event', envelope });
    }
  }

  private broadcastPresence(room: Room): void {
    if (room.closed) return;
    const presence = {
      type: 'presence',
      phoneOnline: room.phone !== null,
      viewers: room.viewers.size,
    };
    if (room.phone) this.send(room.phone, presence);
    for (const viewer of room.viewers) this.send(viewer, presence);
  }

  private notifyRoomClosed(room: Room, reason: ClosedReason): void {
    const closed = { type: 'closed', reason };
    if (room.phone) {
      this.send(room.phone, closed);
      try {
        room.phone.close(1000, reason);
      } catch {
        room.phone.terminate();
      }
    }
    for (const viewer of room.viewers) {
      this.send(viewer, closed);
      try {
        viewer.close(1000, reason);
      } catch {
        viewer.terminate();
      }
    }
    room.phone = null;
    room.viewers.clear();
    this.log('info', { event: 'room_closed', code: codePrefix(room.code), reason }, 'room closed');
  }

  private schedulePhoneOfflineClose(room: Room): void {
    if (room.closed || room.phoneOfflineTimer) return;
    room.phoneOfflineTimer = setTimeout(() => {
      room.phoneOfflineTimer = null;
      if (!room.closed && room.phone === null) {
        this.rooms.close(room, 'disconnected');
      }
    }, this.config.phoneGraceMs);
    room.phoneOfflineTimer.unref();
  }

  private sweep(): void {
    const now = Date.now();
    for (const room of this.rooms.allRooms()) {
      if (room.closed) continue;
      if (room.expiresAt <= now) {
        this.rooms.close(room, 'expired');
        continue;
      }
      if (room.firstViewerAt === null && now - room.createdAt >= this.config.pairingWindowMs) {
        this.rooms.close(room, 'expired');
        continue;
      }
      if (now - room.lastActivity >= this.config.idleTimeoutMs) {
        this.rooms.close(room, 'idle');
      }
    }
    this.helloLimiter.prune(now, Math.max(this.config.wsHelloRateLimit.windowMs, 60_000));
    this.frameLimiter.prune(now, Math.max(this.config.frameRateLimit.windowMs, 60_000));
  }

  private heartbeat(): void {
    for (const ws of this.sockets) {
      if (this.alive.get(ws) === false) {
        ws.terminate();
        continue;
      }
      this.alive.set(ws, false);
      try {
        ws.ping();
      } catch {
        ws.terminate();
      }
    }
  }

  private send(ws: WebSocket, message: unknown): void {
    if (ws.readyState !== WebSocket.OPEN) return;
    // A viewer that cannot keep up must be dropped instead of growing the
    // server's outbound buffer without bound.
    if (ws.bufferedAmount > this.config.maxBufferedBytes) {
      ws.terminate();
      return;
    }
    try {
      ws.send(JSON.stringify(message));
    } catch {
      ws.terminate();
    }
  }

  private sendError(ws: WebSocket, code: string, message: string): void {
    this.send(ws, { type: 'error', code, message });
  }

  private log(level: keyof HubLogger, fields: Record<string, unknown>, message: string): void {
    this.logger?.[level](fields, message);
  }
}
