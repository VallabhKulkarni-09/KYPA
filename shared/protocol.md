# Notification Mirror wire protocol (v1)

This document is the single source of truth for every message and field shared by the
server, the web client and the Android app. Change this file first, then the code. Bump
`v` when a wire or cryptographic format changes.

Status: draft for Phase 0/1. The current version is **v1**.

## 1. Conventions

- Text is UTF-8. JSON objects are UTF-8 JSON.
- Binary values on the wire use **base64url without padding** (RFC 4648 §5), everywhere.
  Never mix base64 standard and base64url.
- `seq` is a positive JSON integer, starting at `1` for each session and increasing by
  exactly `1` per event. It fits in both a JavaScript safe integer and an unsigned 64-bit
  integer: `1 <= seq <= 2^53 - 1`.
- Timestamps (`ts`, `expiresAt`) are integer Unix epoch **milliseconds**.
- REST and API responses are `Cache-Control: no-store`.
- Unknown/expired room lookups return the same generic 404 response.
- Codes are 8 characters from the 32-character alphabet
  `23456789ABCDEFGHJKLMNPQRSTUVWXYZ` (no `0`, `1`, `I`, `O`). The hyphenated display
  form is `XXXX-XXXX`; the wire form is the 8 characters without the hyphen.
- Maximum WebSocket JSON frame size is 16 KB. Maximum padded plaintext size is 8192
  bytes.

## 2. Cryptography (v1)

All byte labels below are exact UTF-8 strings with no trailing newline.

### 2.1 Secret normalisation

1. Apply Unicode **NFKC** to the user-entered secret string.
2. Encode the result as UTF-8.

Do not trim, lowercase or otherwise alter the secret.

### 2.2 Key derivation

Inputs:

- `secret`: normalised UTF-8 bytes of the secret.
- `salt`: 16 random bytes from a CSPRNG, stored in the room info as `salt`.
- `iter`: integer PBKDF2 iteration count. Default and recommended value is `600000`.
  The server accepts a configurable range and rejects rooms outside it (Phase 0
  protocol boundary: `100000 <= iter <= 2000000`; the product default stays `600000`).

Steps:

1. `masterKey = PBKDF2-HMAC-SHA256(secret, salt, iter, dkLen = 32 bytes)`.
2. HKDF-SHA256 with `salt = 32 zero bytes` (RFC 5869 HashLen zeros):
   - `checkKey = HKDF-SHA256(ikm = masterKey, salt = 32 zero bytes, info = "nm-check-v1", len = 32)`
   - `eventsKey = HKDF-SHA256(ikm = masterKey, salt = 32 zero bytes, info = "nm-events-v1", len = 32)`

`checkKey` and `eventsKey` are separate 256-bit keys. Never use `masterKey` directly
for AES.

### 2.3 AES-256-GCM

- 256-bit key, 96-bit (12-byte) nonce, 128-bit (16-byte) authentication tag.
- Ciphertext wire value `ct` is always **ciphertext || tag** (WebCrypto's output
  format), base64url without padding.
- AAD is exact UTF-8 bytes as defined per use below.

### 2.4 Check value

The check value lets a browser confirm the secret without sending it to the server.

- Plaintext: exact UTF-8 bytes `nm-check-v1` (11 bytes).
- Key: `checkKey`.
- AAD: exact UTF-8 bytes `nm1|check`.
- Nonce: 12 random bytes from a CSPRNG (unique for this check value). It is not derived
  from the event counter.
- `ct`: AES-256-GCM ciphertext || tag of the plaintext.
- Room field `check`: base64url without padding of `nonce (12) || ct (11 + 16 = 27)`,
  i.e. 39 bytes -> 52 base64url characters.

The check is created before the room/code is allocated (it is sent in
`POST /api/rooms`), so it is not bound to the code. It is bound to the salt and check
key, which are unique per room.

A browser decrypts `check`, checks it equals `nm-check-v1`, and rejects the secret if
authentication or comparison fails.

### 2.5 Event envelope and plaintext

Envelope (inside an `event` WebSocket message, see §4):

```json
{ "v": 1, "seq": 1042, "nonce": "<base64url, 12 bytes>", "ct": "<base64url, ciphertext+tag>" }
```

- `v`: envelope version, currently `1`.
- `seq`: event sequence number as defined in §1.
- `nonce`: 4-byte random per-session `prefix` followed by the 8-byte **big-endian**
  unsigned encoding of `seq` (12 bytes total). `prefix` is generated once per session
  from a CSPRNG. Never reset or reuse the counter within a session.
- AAD: exact UTF-8 bytes of `nm1|<code>|<seq>` where `<seq>` is the decimal ASCII value
  with no leading zeros. Example: `nm1|K7M2Q9XD|1042`.
- Key: `eventsKey`.
- Plaintext: AES-256-GCM input is the padded JSON below.

Plaintext JSON object (before padding):

```json
{
  "kind": "posted",
  "id": "0|com.example.chat|42|null|10001",
  "pkg": "com.example.chat",
  "app": "Example Chat",
  "title": "Alice",
  "text": "Are we still on for lunch?",
  "ts": 1765800000000,
  "hidden": false
}
```

Fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `kind` | string | One of `posted`, `updated`, `removed`. |
| `id` | string | Notification key/id within the phone. Same id across posted/updated/removed. |
| `pkg` | string | Android package name. |
| `app` | string | App label, or `""` if unavailable. |
| `title` | string | Notification title, or `""` if absent/hidden. |
| `text` | string | Notification text, or `""` if absent/hidden. |
| `ts` | integer | Event time, Unix epoch milliseconds. |
| `hidden` | boolean | `true` when content was redacted/empty or hidden by user setting; then `title` and `text` are `""`. |

Receivers must not rely on JSON key order or whitespace. Every string field is required
(use `""` rather than `null`/omitting).

#### Padding

Before encryption, serialise the plaintext JSON to UTF-8 bytes, then append ASCII space
bytes (`0x20`) until the byte length equals the smallest bucket in
`[256, 512, 1024, 2048, 4096, 8192]` that is `>=` the serialised length. If the
serialised JSON exceeds 8192 bytes, reject/drop the event; it is not sent.

Decryption: decrypt the envelope, UTF-8 decode, remove any trailing `0x20` bytes, then
parse the JSON. `JSON.parse`/`trim` must only remove bytes outside the JSON document;
never modify fields inside the JSON.

### 2.6 Base64url helpers and test vectors

`shared/crypto-vectors.json` contains public test vectors generated by
`shared/tools/generate-vectors.mjs`. All fixture salts, prefixes and nonces in the vector
file are deterministic test data and must never be used by the app in real sessions.

Each vector verifies:

- NFKC secret normalisation;
- PBKDF2 master key;
- HKDF-derived `checkKey` and `eventsKey`;
- check nonce/ct/wire encryption and decryption;
- event nonce construction, AAD bytes, padding, encryption and decryption.

The Node reference, the browser WebCrypto implementation and the Kotlin implementation
in CI must reproduce the exact bytes in that file.

## 3. REST bootstrap

All bodies are JSON. Errors use:

```json
{ "error": { "code": "not_found", "message": "Room not found" } }
```

`message` is non-sensitive human-readable text. Unknown/expired rooms use the same
status and body.

### POST `/api/rooms`

Called by the phone to create a room.

Request body:

```json
{
  "kdf": { "alg": "PBKDF2-HMAC-SHA256", "iter": 600000 },
  "salt": "<base64url, 16 bytes>",
  "check": "<base64url, 39 bytes>",
  "ttlSeconds": 28800
}
```

- `kdf.alg` must be `PBKDF2-HMAC-SHA256`.
- `kdf.iter` must be within the server bounds (default `600000`; Phase 0 bounds
  `100000..2000000`).
- `salt` must decode to 16 bytes; `check` must decode to 39 bytes.
- `ttlSeconds` is requested session lifetime; allowed values for v1 are `3600`
  (1 hour), `28800` (8 hours, default) and `86400` (24 hours). Omit to use the default.

Response `201 Created`:

```json
{ "code": "K7M2Q9XD", "hostToken": "<base64url, 32 random bytes>", "expiresAt": 1765828800000 }
```

`hostToken` is 256 bits from a CSPRNG and is shown only to the phone.

Errors: `400` invalid body, `429` rate limited.

### GET `/api/rooms/:code`

Called by the browser before/while showing the secret prompt. `:code` is the 8-character
wire code.

Response `200 OK`:

```json
{
  "kdf": { "alg": "PBKDF2-HMAC-SHA256", "iter": 600000 },
  "salt": "<base64url, 16 bytes>",
  "check": "<base64url, 39 bytes>",
  "phoneOnline": true,
  "expiresAt": 1765828800000
}
```

`phoneOnline` reflects whether the host WebSocket is currently connected. Salt is
carried at top level alongside `kdf` as in HLD §6.1. Rate limited and generic `404`
(`not_found`) otherwise.

### DELETE `/api/rooms/:code`

Called by the phone to end the session. Requires header:

```
Authorization: Bearer <hostToken>
```

The server compares `hostToken` in constant time. Success: `204 No Content`, room is
deleted immediately and connected clients receive `closed` (`disconnected`). Failure:
`404` generic `not_found` (including wrong token; do not reveal existence) or `429`.

## 4. WebSocket `/ws`

Connect over `wss://` (no cleartext). Text JSON frames only. First frame from a client
must be `hello`.

### Message shapes

| Type | Direction | Fields |
| --- | --- | --- |
| `hello` | client -> server | `{ "type": "hello", "role": "host", "code": "K7M2Q9XD", "hostToken": "..." }` or `{ "type": "hello", "role": "viewer", "code": "K7M2Q9XD" }` |
| `ready` | server -> client | `{ "type": "ready", "role": "host" \| "viewer", "code": "K7M2Q9XD", "viewers": 1, "phoneOnline": true }` |
| `event` | host -> server, server -> viewer | `{ "type": "event", "envelope": { "v": 1, "seq": 1, "nonce": "...", "ct": "..." } }` |
| `presence` | server -> client | `{ "type": "presence", "phoneOnline": true, "viewers": 1 }` |
| `ping` | either | `{ "type": "ping" }` |
| `pong` | either | `{ "type": "pong" }` |
| `closed` | server -> client | `{ "type": "closed", "reason": "expired" \| "disconnected" \| "idle" \| "limit" \| "shutdown" }` |
| `error` | server -> client | `{ "type": "error", "code": "rate_limited", "message": "Too many events" }` |

Server relays the `envelope` object from a host's `event` message unchanged to every
connected viewer in the room, wrapped in a new `event` message. It never decrypts or
inspects the envelope content.

Error codes are lowercase snake_case and non-sensitive; known codes include
`bad_message`, `not_hello`, `invalid_code`, `invalid_role`, `rate_limited`,
`frame_too_large`, `viewer_limit`, `unauthorized`, `unknown_type`, `replaced` (sent to a
host connection when a newer host connection for the same room takes over; the server
then closes the old socket).

On `closed`, the server closes the socket after sending the frame. `closed` reasons:

- `expired` — maximum lifetime or pairing window elapsed;
- `disconnected` — host/phone ended the session or phone did not return within grace;
- `idle` — idle timeout;
- `limit` — limit exceeded (for example viewer cap/timeout policy where applicable);
- `shutdown` — server gracefully restarting; clients must re-pair.

### Defaults from product decisions (v1)

- Maximum viewers per room: `3`.
- Default maximum session lifetime: `8 hours`; selectable `1h`, `8h`, `24h`.
- Reload buffer: last `50` encrypted frames, at most `10 minutes` old, ciphertext
  only, in memory only.
- Pairing window, idle timeout and reconnect grace are server configuration values
  implemented in Phase 1; no wire change is expected when their numeric defaults are
  tuned.

## 5. Room and privacy rules tied to the protocol

- Never log or persist secrets, keys, plaintext notification fields or full codes.
- Server room state and the reload buffer live only in memory.
- Web client parses decrypted JSON and renders notification fields with DOM
  `textContent` (never `innerHTML`); all notification fields are untrusted input.
- Browser rejects any event envelope where `v != 1`, `seq` is not strictly greater than
  the last accepted `seq`, or AES-GCM authentication fails; a `seq` jump shows a gap
  marker rather than accepting a reordered stream.
