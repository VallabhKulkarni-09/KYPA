import type { RateLimitRule } from './config.js';

interface Bucket {
  timestamps: number[];
}

/**
 * In-memory sliding-window limiter. State disappears on restart, like the rest
 * of the server. Used for per-IP REST/hello limits and per-room frame limits.
 */
export class SlidingWindowRateLimiter {
  private readonly buckets = new Map<string, Bucket>();

  take(key: string, rule: RateLimitRule, now = Date.now()): boolean {
    const cutoff = now - rule.windowMs;
    const bucket = this.buckets.get(key) ?? { timestamps: [] };
    bucket.timestamps = bucket.timestamps.filter((timestamp) => timestamp > cutoff);
    if (bucket.timestamps.length >= rule.limit) {
      this.buckets.set(key, bucket);
      return false;
    }
    bucket.timestamps.push(now);
    this.buckets.set(key, bucket);
    return true;
  }

  prune(now = Date.now(), maxWindowMs = 60 * 60 * 1000): void {
    const cutoff = now - maxWindowMs;
    for (const [key, bucket] of this.buckets) {
      bucket.timestamps = bucket.timestamps.filter((timestamp) => timestamp > cutoff);
      if (bucket.timestamps.length === 0) this.buckets.delete(key);
    }
  }

  clear(): void {
    this.buckets.clear();
  }
}
