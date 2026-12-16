import type { WebSocket } from 'ws';
import type { ServerConfig } from './config.js';
import { generateCode, isValidCode } from './codes.js';
import type { ClosedReason, EventEnvelope, KdfParams } from './protocol.js';

export interface BufferedEvent {
  envelope: EventEnvelope;
  receivedAt: number;
}

export interface Room {
  code: string;
  hostToken: string;
  kdf: KdfParams;
  salt: string;
  check: string;
  createdAt: number;
  expiresAt: number;
  lastActivity: number;
  firstViewerAt: number | null;
  phone: WebSocket | null;
  viewers: Set<WebSocket>;
  buffer: BufferedEvent[];
  phoneOfflineTimer: NodeJS.Timeout | null;
  closed: boolean;
}

export interface RoomInfo {
  kdf: KdfParams;
  salt: string;
  check: string;
  phoneOnline: boolean;
  expiresAt: number;
}

export interface CreateRoomInput {
  hostToken: string;
  kdf: KdfParams;
  salt: string;
  check: string;
  ttlSeconds: number;
  now?: number;
}

export type RoomClosedHandler = (room: Room, reason: ClosedReason) => void;

export class RoomStore {
  private readonly rooms = new Map<string, Room>();
  private onClosed: RoomClosedHandler = () => {};

  constructor(private readonly config: ServerConfig) {}

  setOnClosed(handler: RoomClosedHandler): void {
    this.onClosed = handler;
  }

  createRoom(input: CreateRoomInput): Room {
    const now = input.now ?? Date.now();
    let code = generateCode();
    let attempts = 0;
    while (this.rooms.has(code)) {
      code = generateCode();
      attempts += 1;
      if (attempts > 100) throw new Error('could not allocate a unique room code');
    }
    const room: Room = {
      code,
      hostToken: input.hostToken,
      kdf: input.kdf,
      salt: input.salt,
      check: input.check,
      createdAt: now,
      expiresAt: now + input.ttlSeconds * 1000,
      lastActivity: now,
      firstViewerAt: null,
      phone: null,
      viewers: new Set(),
      buffer: [],
      phoneOfflineTimer: null,
      closed: false,
    };
    this.rooms.set(code, room);
    return room;
  }

  get(code: string): Room | undefined {
    if (!isValidCode(code)) return undefined;
    return this.rooms.get(code);
  }

  getInfo(code: string, now = Date.now()): RoomInfo | null {
    const room = this.get(code);
    if (!room) return null;
    if (room.expiresAt <= now) {
      this.close(room, 'expired');
      return null;
    }
    return {
      kdf: room.kdf,
      salt: room.salt,
      check: room.check,
      phoneOnline: room.phone !== null,
      expiresAt: room.expiresAt,
    };
  }

  close(room: Room, reason: ClosedReason): void {
    if (room.closed) return;
    room.closed = true;
    this.rooms.delete(room.code);
    if (room.phoneOfflineTimer) {
      clearTimeout(room.phoneOfflineTimer);
      room.phoneOfflineTimer = null;
    }
    this.onClosed(room, reason);
  }

  deleteByCode(code: string, now = Date.now()): boolean {
    const room = this.get(code);
    if (!room) return false;
    if (room.expiresAt <= now) {
      this.close(room, 'expired');
      return false;
    }
    this.close(room, 'disconnected');
    return true;
  }

  bufferEvent(room: Room, envelope: EventEnvelope, now = Date.now()): void {
    room.buffer.push({ envelope, receivedAt: now });
    const cutoff = now - this.config.bufferMaxAgeMs;
    room.buffer = room.buffer
      .filter((entry) => entry.receivedAt > cutoff)
      .slice(-this.config.bufferMaxFrames);
  }

  bufferedEvents(room: Room, now = Date.now()): EventEnvelope[] {
    const cutoff = now - this.config.bufferMaxAgeMs;
    return room.buffer
      .filter((entry) => entry.receivedAt > cutoff)
      .map((entry) => entry.envelope);
  }

  touch(room: Room, now = Date.now()): void {
    room.lastActivity = now;
  }

  allRooms(): Room[] {
    return [...this.rooms.values()];
  }
}
