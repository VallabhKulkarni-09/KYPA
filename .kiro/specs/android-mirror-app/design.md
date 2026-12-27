# Design Document: android-mirror-app

Status: draft for review · Scope: HLD Phase 2 MVP (plus the minimum Phase 3/4 pieces the
MVP cannot work without) · Contract: `shared/protocol.md` v1 and the existing relay in
`server/` (no wire change proposed).

## Overview

The user keeps the phone in another room and wants to read its notifications (read-only)
in a laptop browser. The browser side already exists: the relay server (`server/`) and web
client (`web/`) implement pairing, check-value verification, decryption and the live feed.
This design covers the missing piece, the **Android product app**: it creates a room,
derives keys from a user secret, listens to notifications, encrypts each one and streams
it to the relay as a v1 `event` envelope.

The app is a Flutter UI on top of a Kotlin native layer (HLD §4, §5.1, §16.5). Everything
security-relevant runs in Kotlin: the secret, the derived keys, the sequence counter, the
WebSocket, the notification listener and the foreground service. Flutter only sends
commands (start, stop, set filters) and renders status. The Kotlin crypto is the existing,
vector-tested `shared/kotlin/.../nm/crypto/CryptoEngine.kt`, compiled into the app from
the same source file so there is one implementation.

The session lives only in process memory. Losing the process loses the key, the host token
and the `seq` counter. Because the browser rejects any `seq` that does not increase and a
nonce must never repeat, the app never resumes a session after process death: it shows
"Session ended" and the user starts a new room. The old room closes on the server after
the 2-minute phone grace period.

### Decisions this design takes (defaults from HLD / server)

| Topic | Default in this design | Source |
| --- | --- | --- |
| Room code | Allocated by the server, 8 chars, shown as `XXXX-XXXX` | HLD §3, `server/src/codes.ts` |
| Secret | ≥ 10 characters after NFKC, common secrets rejected, "Generate passphrase" button | HLD §7.1 |
| Session lifetime | 1 h / **8 h** / 24 h | `docs/decisions.md` #2 |
| Viewers | Up to 3, count shown on the phone | `docs/decisions.md` #3 |
| App filter | Allow list, empty by default; banking/messaging never pre-selected | HLD §5.1 |
| Hidden content | Empty/blank or suspended content is sent as `hidden: true`, never dropped | HLD §16.5, `docs/android17-findings.md` |
| Offline notifications | Small bounded queue during a short reconnect; otherwise dropped (gap marker in browser) | HLD §9 |
| Process death | Session ends; no resume; new room required | protocol §2.5 (nonce/seq) |

### Open questions for the product owner (not decided here)

**OQ-1. User-chosen short code and short secret.** The user's example used a self-chosen
code (`mnbvc`) and a 5-character secret (`12345`). This design keeps the HLD behaviour
(server code + strong secret) because:

- Anyone who knows a code can call `GET /api/rooms/:code`, take the salt and check value,
  and guess secrets **offline**, with no rate limit (HLD §7.1). At 600,000 PBKDF2
  iterations a single modern GPU manages very roughly 10⁴ guesses per second (estimate,
  not measured here). All 5-digit secrets (10⁵) fall in seconds; a random 10-character
  lowercase secret (~47 bits) takes centuries on the same hardware.
- A user-chosen code is predictable (people reuse words and keyboard runs such as
  `mnbvc`). An attacker can poll common codes, wait for a room to appear, and then attack
  its secret offline. They can also squat a popular code before the user creates it.
- The current server ignores any client code; supporting one is a REST change
  (`POST /api/rooms` body) that must go into `shared/protocol.md` first.

Options to decide between:

| Option | Convenience | Security effect | Work |
| --- | --- | --- | --- |
| A. Keep server code + ≥10-char secret + generator (this design) | Type an 8-char code and a passphrase | As designed in HLD | None extra |
| B. Phone-only memorable label ("Desk laptop") shown beside the code | Easier to recognise, URL unchanged | None | Small, phone only |
| C. User-chosen code (wire change, server checks uniqueness, minimum length) | Memorable URL | Predictable codes → targeted offline guessing and squatting; needs a strong secret even more | Protocol + server + web + app |
| D. QR / link pairing later: `website.com/<code>#k=<random key>` (fragment never reaches the server) | Scan or click, no typing | Removes secret guessing entirely | Deferred per `docs/decisions.md` #4 |
| E. PAKE (SPAKE2/OPAQUE) | Short secrets become acceptable | Online-only guessing, server can rate-limit | Large (HLD §7.1 future) |

A short secret like `12345` is not acceptable under any option except E.

**OQ-2. Idle timeout vs a quiet phone.** The server closes a room after 30 minutes with no
events and no client JSON activity (`idleTimeoutMs`; `ws-hub.ts` only calls `touch` on
`hello`, `event` and JSON `ping`). The web client sends no JSON pings, so a quiet hour
would end the session even though both sides are connected. This design has the phone
send a JSON `{"type":"ping"}` every 60 s, which keeps the room alive until its TTL while
the phone is connected. That effectively turns the idle timeout into "phone gone" detection
(already covered by the 2-minute grace). Confirm this is acceptable, or decide a server
change (for example idle = no viewer for N minutes).

**OQ-3. Pairing window.** A room with no viewer closes after 10 minutes
(`pairingWindowMs`). The user's flow ("while working I open the website") fits only if the
laptop connects within 10 minutes of creating the room. The phone shows a countdown for
this. Confirm 10 minutes, or choose a longer value (server config only, no wire change).

**OQ-4. Foreground service type.** Must be chosen from current official docs and verified
on the S24 (HLD §16.1, §16.5). Facts checked on 2026-12-16:
[Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
and [Android 15 behaviour changes](https://developer.android.com/about/versions/15/behavior-changes-15)
say `dataSync` services get 6 hours per 24 hours in total, after which the system calls
`Service.onTimeout(int, int)`. That conflicts with the 8 h default and 24 h option, so
`dataSync` is not suitable on its own. The leading candidate is `specialUse` with
`FOREGROUND_SERVICE_SPECIAL_USE` and the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property
(already noted in `docs/android17-findings.md`). Its Play-policy implications do not block
v1 (APK distribution). This stays an open item until an implementation task re-reads the
docs and a device test confirms the service survives a long screen-off run on the S24.

## Architecture

```mermaid
graph TD
    subgraph Phone["Android app (single process)"]
        subgraph Flutter["Flutter UI (Dart)"]
            UI_Onb[Onboarding / permission]
            UI_Conn[Connect: TTL, secret, generator]
            UI_Sess[Session status: code, viewers, countdown, Disconnect]
            UI_Filt[App allow list]
        end
        subgraph Native["Kotlin native layer"]
            Plugin[MirrorPlugin\nMethodChannel nm/control\nEventChannel nm/status]
            Svc[SessionService\nforeground service]
            Ctl[SessionController\npure Kotlin]
            Enc[EventEncryptor\nkey, prefix, seq]
            Sock[MirrorSocket\nOkHttp WebSocket]
            Rest[RoomClient\nOkHttp REST]
            Lst[MirrorListenerService\nNotificationListenerService]
            Par[NotificationParser]
            Flt[EventFilter + FilterStore]
            Reg[SessionRegistry\nin-memory singleton]
            CE[CryptoEngine\nshared/kotlin source]
            Sec[SecretPolicy + PassphraseGenerator]
        end
    end
    Relay[Relay server\nserver/ Fastify + ws]
    Web[Web client\nweb/ WebCrypto]

    UI_Onb & UI_Conn & UI_Sess & UI_Filt <--> Plugin
    Plugin --> Svc
    Plugin --> Sec
    Plugin --> Flt
    Svc --> Ctl
    Ctl --> Rest
    Ctl --> Sock
    Ctl --> Enc
    Enc --> CE
    Ctl --> CE
    Lst --> Par --> Flt --> Reg --> Ctl
    Rest -- HTTPS POST/DELETE /api/rooms --> Relay
    Sock -- WSS /ws host --> Relay
    Relay -- WSS /ws viewer --> Web
```

### Process and threading model

- One Android process. `MirrorListenerService` and `SessionService` run in it, so they
  share `SessionRegistry` (a Kotlin `object`) without IPC.
- `SessionController` owns a **single-threaded executor** (`sessionExecutor`). Every state
  change, encryption and send runs on it. This makes `seq` assignment and the send queue
  race-free without locks.
- PBKDF2 (600,000 iterations) runs on `sessionExecutor` too, never on the main thread. Its
  duration on the S24 and on a mid-range device must be measured (HLD §16.4).
- OkHttp callbacks hop onto `sessionExecutor` before touching state.
- The Flutter engine is not needed for mirroring. If the UI is closed, the service keeps
  running; reopening the UI re-subscribes to `nm/status` and receives the current snapshot.

### Repository layout

Follows HLD §16.2 and `android/README.md`:

```
android/
  capture-test/          existing diagnostic app (unchanged)
  pubspec.yaml           Flutter project root (new)
  lib/                   Dart UI
  android/app/src/main/kotlin/com/notificationmirror/app/
      MainActivity.kt  MirrorPlugin.kt  SessionService.kt  MirrorListenerService.kt
      SessionRegistry.kt  FilterStore.kt  SettingsIntents.kt
      core/              pure Kotlin, no android.* imports (JVM unit-testable)
        SessionController.kt  EventEncryptor.kt  NotificationParser.kt  EventFilter.kt
        MirrorSocket.kt  RoomClient.kt  Backoff.kt  SecretPolicy.kt  PassphraseGenerator.kt
        Wire.kt (JSON build/parse)
  android/app/src/test/kotlin/...   JVM unit + property tests, vector test
```

`CryptoEngine.kt` is compiled from `shared/kotlin/src/main/kotlin` by adding that
directory as a Kotlin source dir in the app module, so there is one copy. (The exact
Gradle DSL for extra Kotlin source dirs under the pinned AGP must be checked during
implementation; fall back to a Gradle copy task if needed.)

## Sequence Diagrams

### Create a room and start mirroring

```mermaid
sequenceDiagram
    participant U as User
    participant F as Flutter UI
    participant P as MirrorPlugin
    participant S as SessionService / Controller
    participant C as CryptoEngine
    participant R as Relay
    participant B as Browser

    U->>F: Pick TTL, type or generate secret, tap Connect
    F->>P: start(secret, ttlSeconds)
    P->>P: SecretPolicy.validate(secret)
    P->>S: startForegroundService(START)
    S->>S: status = Deriving
    S->>C: salt=random16, masterKey=PBKDF2(secret, salt, 600000)
    C-->>S: checkKey, eventsKey (masterKey wiped)
    S->>C: check = nonce12 || AES-GCM(checkKey, "nm-check-v1", aad "nm1|check")
    S->>R: POST /api/rooms {kdf, salt, check, ttlSeconds}
    R-->>S: 201 {code, hostToken, expiresAt}
    S->>S: prefix=random4, seq=0, status = Connecting
    S->>R: WSS /ws hello {role: host, code, hostToken}
    R-->>S: ready {viewers: 0, phoneOnline: true}
    S-->>F: status Live(code, viewers 0, pairingDeadline)
    U->>B: open website.com/<code>, type secret
    B->>R: GET /api/rooms/<code>, derive, verify check
    B->>R: WSS hello {role: viewer}
    R-->>S: presence {viewers: 1}
    S-->>F: status Live(viewers 1)
```

### Notification to browser

```mermaid
sequenceDiagram
    participant A as Other app
    participant L as MirrorListenerService
    participant N as NotificationParser
    participant E as EventFilter
    participant Ctl as SessionController
    participant Enc as EventEncryptor
    participant R as Relay
    participant B as Browser

    A->>L: onNotificationPosted(sbn, rankingMap)
    L->>L: RawNotification.from(sbn, ranking, label)
    L->>N: parse(raw)
    N-->>L: ParsedNotification(title, text, contentHidden)
    L->>E: decide(parsed, filters)
    alt skipped (own, ongoing, group summary, not allowed)
        E-->>L: Skip(reason)
    else mirror
        E-->>L: Send(plaintext event)
        L->>Ctl: submit(event)  (via SessionRegistry)
        Ctl->>Enc: encrypt(event)  seq = seq + 1
        Enc-->>Ctl: Envelope(v 1, seq, nonce, ct)
        Ctl->>R: {type: event, envelope}
        R->>B: {type: event, envelope}
        B->>B: decrypt, check seq, render
    end
```

### Network drop and reconnect

```mermaid
sequenceDiagram
    participant Ctl as SessionController
    participant Sock as MirrorSocket
    participant R as Relay

    Sock-->>Ctl: onFailure / onClosed (not a server "closed")
    Ctl->>Ctl: status = Reconnecting(attempt n), start graceDeadline = now + 110 s
    loop until connected or graceDeadline
        Ctl->>Sock: connect after Backoff.delay(n) or on NetworkCallback.onAvailable
        Sock->>R: hello {role: host, code, hostToken}
        alt ready
            R-->>Sock: ready
            Ctl->>Sock: flush queued envelopes in seq order
            Ctl->>Ctl: status = Live
        else error invalid_code / closed
            R-->>Sock: error or closed(reason)
            Ctl->>Ctl: end(reason), stop service
        end
    end
    Ctl->>Ctl: graceDeadline passed: end(PhoneOfflineTooLong)
```

The local deadline (110 s) is deliberately shorter than the server's 2-minute grace, so
the phone never keeps queuing envelopes for a room the server has already closed.

### End of session

```mermaid
sequenceDiagram
    participant U as User
    participant N as FGS notification / Flutter
    participant Ctl as SessionController
    participant R as Relay
    participant B as Browser

    U->>N: tap Disconnect
    N->>Ctl: stop()
    Ctl->>R: DELETE /api/rooms/<code> (Authorization: Bearer hostToken)
    R->>B: closed {reason: disconnected}
    R-->>Ctl: 204 (or 404: already gone, treated as success)
    Ctl->>Ctl: wipe keys, token, queue; status = Ended(UserStopped)
    Ctl->>N: stopForeground, stopSelf
```

## Session state machine (phone side)

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Deriving: start(secret, ttl)
    Deriving --> CreatingRoom: keys ready
    Deriving --> Ended: cancelled / error
    CreatingRoom --> Connecting: 201 code, hostToken
    CreatingRoom --> Ended: 400 / 429 / network error
    Connecting --> Live: ready
    Connecting --> Reconnecting: socket failure
    Live --> Reconnecting: socket failure
    Reconnecting --> Live: ready
    Reconnecting --> Ended: grace deadline / invalid_code / unauthorized
    Live --> Ended: closed(reason) / stop() / TTL reached / FGS timeout
    Connecting --> Ended: closed / error
    Ended --> Idle: user acknowledges
```

`Ended` is terminal for that room. There is no transition from `Ended` back to `Live`;
a new room always means a new salt, keys, prefix and `seq = 0`.

## Components and Interfaces

### Flutter UI (Dart)

| Screen | Purpose |
| --- | --- |
| Welcome / permission | Explains what is sent and that the server cannot read it, including the offline-guessing caveat (HLD §10.2). Shows Notification Access state, button to open the listener settings (with fallback), and on Android 13+ guidance for "restricted settings" for sideloaded APKs. Requests `POST_NOTIFICATIONS` on 13+ so the FGS notification is visible. |
| App allow list | Lists launchable apps with a switch each. Nothing selected by default. |
| Connect | TTL picker (1 h / 8 h / 24 h), secret field with `FLAG_SECURE`, strength feedback, "Generate passphrase" button, Connect. Shows the derivation progress and a Cancel button. |
| Session | Code in `XXXX-XXXX` form and the URL, viewers count, phone connection state, pairing-window countdown until the first viewer joins, session countdown, Disconnect. |
| Ended | Reason in plain words and "Start new session". |

The secret is passed to Kotlin once in the `start` call. Dart never stores it; the text
field is cleared right after the call. Dart strings cannot be wiped, which is a known
limitation (HLD §7).

### MirrorPlugin (Kotlin, channel boundary)

**Purpose**: The only bridge between Dart and native code.

Method channel `nm/control`:

| Method | Arguments | Result | Errors |
| --- | --- | --- | --- |
| `getPermissions` | none | `{listenerGranted, postNotificationsGranted, sdkInt}` | none |
| `openListenerSettings` | none | `bool` opened | none |
| `validateSecret` | `{secret}` | `{ok, reason?}` (reason: `too_short`, `too_common`) | none |
| `generatePassphrase` | none | `String` | none |
| `start` | `{secret, ttlSeconds}` | `null` (progress via status) | `invalid_secret`, `invalid_ttl`, `listener_not_granted`, `already_running` |
| `cancel` | none | `null` | none |
| `stop` | none | `null` | none |
| `listApps` | none | `[{pkg, label, allowed}]` | none |
| `setAllowed` | `{pkg, allowed}` | `null` | none |
| `getStatus` | none | status map (same as event below) | none |

Event channel `nm/status` emits a `StatusSnapshot` map on every change:
`{state, code?, displayCode?, url?, viewers, phoneOnline, expiresAt?, pairingDeadline?,
reconnectAttempt?, endReason?, lastEventAt?, droppedCount}`. It never contains the
secret, keys, host token or notification content.

```kotlin
class MirrorPlugin(
    private val context: Context,
    private val filters: FilterStore,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result)
    override fun onListen(arguments: Any?, events: EventChannel.EventSink)
    override fun onCancel(arguments: Any?)
}
```

### SessionService (Android foreground service)

**Purpose**: Keeps the process alive while mirroring and owns the `SessionController`.

```kotlin
class SessionService : Service() {
    // ACTION_START carries no secret in the Intent; the secret is handed over in memory
    // through SessionRegistry.pendingStart so it never enters the Intent/Bundle system.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int  // START_NOT_STICKY
    override fun onTimeout(startId: Int, fgsType: Int)   // API 35+: end session, stopSelf()
    override fun onDestroy()                              // controller.stop(EndReason.ServiceDestroyed)
    override fun onBind(intent: Intent?): IBinder? = null
}
```

**Responsibilities**:
- Calls `startForeground` immediately with the "Mirroring · Connecting" notification and the
  chosen FGS type (OQ-4). Notification text shows the code, viewer count and a
  **Disconnect** action (`PendingIntent` to `ACTION_STOP`).
- Returns `START_NOT_STICKY`: if the system kills the process, the session must not
  restart, because keys and `seq` are gone.
- Updates the notification when viewers change, so the user sees an unexpected extra
  viewer on the phone.

### SessionController (pure Kotlin core)

**Purpose**: The session state machine, encryption and outbound queue. No Android imports,
so JVM tests and a JVM-to-real-server integration test can drive it.

```kotlin
class SessionController(
    private val rooms: RoomClient,
    private val socketFactory: MirrorSocket.Factory,
    private val clock: Clock,
    private val random: SecureRandomSource,
    private val executor: SerialExecutor,
    private val onStatus: (StatusSnapshot) -> Unit,
    private val config: SessionConfig = SessionConfig(),
) {
    fun start(secret: CharArray, ttlSeconds: Int)
    fun cancel()
    fun submit(event: PlainEvent)          // called by the listener path
    fun stop(reason: EndReason = EndReason.UserStopped)
    fun onNetworkAvailable()               // from ConnectivityManager.NetworkCallback
    val status: StatusSnapshot
}
```

### EventEncryptor

**Purpose**: Turns a `PlainEvent` into a v1 envelope; the only owner of `eventsKey`,
`prefix` and `seq`.

```kotlin
class EventEncryptor(
    private val code: String,
    private var eventsKey: ByteArray?,     // 32 bytes, wiped by destroy()
    private val prefix: ByteArray,         // 4 random bytes per session
) {
    var lastSeq: Long = 0; private set
    fun encrypt(event: PlainEvent): Envelope
    fun destroy()
}
```

### MirrorListenerService

**Purpose**: Receives notifications, builds a `RawNotification` snapshot from Android
types, and hands it to the pure-Kotlin parser and filter.

```kotlin
class MirrorListenerService : NotificationListenerService() {
    override fun onListenerConnected()            // SessionRegistry.listenerConnected = true
    override fun onListenerDisconnected()         // = false; requestRebind(component); status warning
    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?)
    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?, reason: Int)
}
```

**Responsibilities**:
- Does nothing (no parsing) when no session is `Live`/`Reconnecting`, so content is not
  touched when not needed.
- Overrides the same callback overloads as the capture test so each event is handled once
  (AOSP source inspection, still to be confirmed on the S24).
- Catches every exception per callback, reports only the exception class name in status,
  never content (HLD §16.9: errors are surfaced, not silenced).

### NotificationParser (pure Kotlin)

**Purpose**: Chooses the title and text to mirror and decides `contentHidden`.

```kotlin
object NotificationParser {
    fun parse(raw: RawNotification): ParsedNotification
}
```

### EventFilter and FilterStore

```kotlin
object EventFilter {
    fun decidePosted(raw: RawNotification, parsed: ParsedNotification,
                     filters: FilterSnapshot, sentKeys: SentKeys, nowMs: Long): Decision
    fun decideRemoved(raw: RawNotification, filters: FilterSnapshot,
                      sentKeys: SentKeys, nowMs: Long): Decision
}

class FilterStore(prefs: SharedPreferences) {     // stores package names only
    fun snapshot(): FilterSnapshot
    fun setAllowed(pkg: String, allowed: Boolean)
}
```

`FilterSnapshot` reserves a `hiddenPackages` set for the per-app "hide content" mode
(HLD Phase 4). The MVP UI may leave it empty; the filter already honours it.

### MirrorSocket (OkHttp WebSocket wrapper)

```kotlin
class MirrorSocket(
    private val client: OkHttpClient,           // pingInterval(25 s) for transport keep-alive
    private val wsUrl: String,                  // wss:// only
    private val listener: Listener,
) {
    interface Listener {
        fun onReady(viewers: Int)
        fun onPresence(phoneOnline: Boolean, viewers: Int)
        fun onClosedByServer(reason: String)
        fun onServerError(code: String)
        fun onTransportFailure()
    }
    fun interface Factory { fun create(listener: Listener): MirrorSocket }
    fun open(code: String, hostToken: String)
    fun send(text: String): Boolean            // false if not open or queue too large
    fun close()
}
```

### RoomClient (OkHttp REST)

```kotlin
class RoomClient(private val client: OkHttpClient, private val baseUrl: String /* https:// */) {
    fun create(req: CreateRoomRequest): CreateRoomResult        // POST /api/rooms
    fun delete(code: String, hostToken: String): DeleteResult   // DELETE /api/rooms/:code
}
```

### SecretPolicy and PassphraseGenerator

```kotlin
object SecretPolicy {
    const val MIN_CODE_POINTS = 10
    fun validate(secret: CharArray): SecretCheck          // Ok | TooShort | TooCommon
}

class PassphraseGenerator(private val words: List<String>, private val random: SecureRandom) {
    fun generate(wordCount: Int = 5): String               // words joined with "-"
}
```

### SettingsIntents

Opens `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`; falls back to the app details
page, then to `Settings.ACTION_SETTINGS`, if an intent cannot be resolved (HLD §16.5).
The Samsung sleeping-apps and battery help screen is Phase 3 (see Scope).

## Data Models

```kotlin
// Snapshot of Android data, built in MirrorListenerService. All fields nullable where
// Android may omit them. Never logged, never persisted.
data class RawNotification(
    val key: String,
    val pkg: String,
    val appLabel: String?,
    val postTime: Long,
    val isOngoing: Boolean,
    val isGroupSummary: Boolean,
    val isForegroundService: Boolean,
    val title: String?, val titleBig: String?, val conversationTitle: String?,
    val text: String?, val bigText: String?, val subText: String?,
    val textLines: List<String?>?,
    val lastMessage: MessageSnippet?,            // last MessagingStyle message, if any
    val rankingSuspended: Boolean?,              // API 28+
)
data class MessageSnippet(val sender: String?, val text: String?)

data class ParsedNotification(val title: String, val text: String, val contentHidden: Boolean)

enum class Kind(val wire: String) { POSTED("posted"), UPDATED("updated"), REMOVED("removed") }

// Plaintext JSON object of protocol §2.5.
data class PlainEvent(
    val kind: Kind, val id: String, val pkg: String, val app: String,
    val title: String, val text: String, val ts: Long, val hidden: Boolean,
)

data class Envelope(val v: Int = 1, val seq: Long, val nonce: String, val ct: String)

data class FilterSnapshot(
    val ownPackage: String,
    val allowed: Set<String>,
    val hiddenPackages: Set<String> = emptySet(),
)

sealed interface Decision {
    data class Send(val event: PlainEvent) : Decision
    data class Skip(val reason: SkipReason) : Decision
}
enum class SkipReason { OWN, ONGOING, FOREGROUND_SERVICE, GROUP_SUMMARY, NOT_ALLOWED, NOT_SENT_BEFORE }

data class SessionConfig(
    val iterations: Int = CryptoEngine.DEFAULT_ITERATIONS,  // 600_000
    val allowedTtls: Set<Int> = setOf(3600, 28800, 86400),
    val localGraceMs: Long = 110_000,          // < server phoneGraceMs (120 s)
    val jsonPingIntervalMs: Long = 60_000,     // OQ-2
    val queueMaxFrames: Int = 50,
    val maxTitleChars: Int = 200,
    val maxTextChars: Int = 2_000,
    val sentKeysCapacity: Int = 1_000,
    val backoffBaseMs: Long = 1_000,
    val backoffCapMs: Long = 30_000,
)

enum class EndReason {
    UserStopped, Cancelled, ServerExpired, ServerDisconnected, ServerIdle, ServerLimit,
    ServerShutdown, Replaced, Unauthorized, InvalidCode, PhoneOfflineTooLong,
    CreateFailed, RateLimited, FgsTimeout, ServiceDestroyed, InternalError,
}
```

**Validation rules**

- `PlainEvent`: every string field present (`""` instead of null); `hidden == true` ⇒
  `title == "" && text == ""`; `ts` is epoch ms; `id` is the `StatusBarNotification` key.
- Serialized plaintext JSON ≤ 8192 bytes before padding (titles/texts are truncated to fit,
  see `buildPlaintext`).
- `Envelope.seq` in `1..2^53-1`, `nonce` decodes to 12 bytes, all base64url unpadded.
- `ttlSeconds ∈ {3600, 28800, 86400}`; base URLs must be `https://` / `wss://`.
- `FilterStore` persists only package names (allowed and hidden sets). No notification
  text, keys, codes or secrets are ever persisted.

### Server message handling on the phone

| Inbound | Phone action |
| --- | --- |
| `ready` | Status `Live`, set viewers, flush queue |
| `presence` | Update viewers; update FGS notification |
| `ping` | Reply `pong` |
| `pong` | Ignore |
| `closed(reason)` | End session with mapped reason, no reconnect |
| `error(rate_limited)` on event | Count as dropped, keep session |
| `error(replaced)` | End session (`Replaced`); another host connection took over. Note: `replaced` is sent by `ws-hub.ts` but missing from the error list in `shared/protocol.md` §4; add it there (documentation fix, no wire change). |
| `error(invalid_code / unauthorized)` | End session, no reconnect |
| `error(bad_message / unknown_type / frame_too_large)` | End session (`InternalError`): this is a bug in the app |
| unknown type | Ignore (forward compatible) |

## Algorithmic Pseudocode

The algorithms are written in Kotlin, the language of the native layer.

### Session start

```kotlin
// Runs on sessionExecutor.
fun startSession(secret: CharArray, ttlSeconds: Int) {
    require(state == State.Idle)
    require(ttlSeconds in config.allowedTtls)
    require(SecretPolicy.validate(secret) == SecretCheck.Ok)
    publish(State.Deriving)

    val salt = random.bytes(16)
    var master: ByteArray? = null
    try {
        master = CryptoEngine.deriveMasterKey(String(secret), salt, config.iterations)
        if (cancelled) return end(EndReason.Cancelled)
        val checkKey = CryptoEngine.deriveCheckKey(master)
        val eventsKey = CryptoEngine.deriveEventsKey(master)
        val checkNonce = random.bytes(12)
        val checkCt = CryptoEngine.aesGcmEncrypt(
            checkKey, checkNonce, CryptoEngine.checkAad(),
            CryptoEngine.CHECK_PLAINTEXT.toByteArray(Charsets.UTF_8))
        val check = CryptoEngine.base64UrlEncode(CryptoEngine.checkWire(checkNonce, checkCt))
        checkKey.fill(0)

        publish(State.CreatingRoom)
        val created = rooms.create(CreateRoomRequest(
            kdf = Kdf(CryptoEngine.KDF_ALG, config.iterations),
            salt = CryptoEngine.base64UrlEncode(salt), check = check, ttlSeconds = ttlSeconds))
        when (created) {
            is CreateRoomResult.Ok -> {
                session = Session(created.code, created.hostToken, created.expiresAt,
                    pairingDeadline = clock.now() + PAIRING_WINDOW_HINT_MS,
                    encryptor = EventEncryptor(created.code, eventsKey, random.bytes(4)))
                connect()
            }
            is CreateRoomResult.RateLimited -> { eventsKey.fill(0); end(EndReason.RateLimited) }
            is CreateRoomResult.Failed -> { eventsKey.fill(0); end(EndReason.CreateFailed) }
        }
    } finally {
        master?.fill(0)
        secret.fill('\u0000')
        // String(secret) above creates an immutable copy that cannot be wiped (best effort,
        // HLD §7). Keep its lifetime to this function.
    }
}
```

**Preconditions:** state is `Idle`; listener access granted; `secret` passes
`SecretPolicy`; `ttlSeconds` allowed; base URL is `https`.

**Postconditions:**
- On success: state `Connecting`; exactly one room created; `encryptor.lastSeq == 0`;
  a fresh 16-byte salt and 4-byte prefix were drawn from `SecureRandom`.
- On any failure: state `Ended`, no key material referenced by the controller.
- `secret` and `masterKey` arrays are zero-filled on every path.
- The secret, keys and host token never appear in status, logs or persisted storage.

**Loop invariants:** N/A.

### Encrypt one event

```kotlin
// Runs on sessionExecutor; the only place seq changes.
fun EventEncryptor.encrypt(event: PlainEvent): Envelope {
    val key = checkNotNull(eventsKey) { "encryptor destroyed" }
    val seq = lastSeq + 1
    require(seq <= MAX_SAFE_SEQ)                       // 2^53 - 1
    val json = Wire.plaintextJson(event)               // all 8 fields, strings never null
    val padded = CryptoEngine.padPlaintextJson(json)   // throws if > 8192 bytes
    val nonce = CryptoEngine.buildEventNonce(prefix, seq)
    val ct = CryptoEngine.aesGcmEncrypt(key, nonce, CryptoEngine.eventAad(code, seq), padded)
    lastSeq = seq                                      // commit only after success
    return Envelope(1, seq, CryptoEngine.base64UrlEncode(nonce), CryptoEngine.base64UrlEncode(ct))
}
```

**Preconditions:** encryptor not destroyed; `Wire.plaintextJson(event)` is ≤ 8192 bytes
(guaranteed by `buildPlaintext`).

**Postconditions:** `result.seq == old lastSeq + 1`; `lastSeq` advanced by exactly 1;
`nonce == prefix || uint64_be(seq)`; AAD is `nm1|<code>|<seq>`; decrypting with the same
`eventsKey` and unpadding yields `json`. If an exception is thrown, `lastSeq` is unchanged.

**Loop invariants:** N/A.

### Build the plaintext within the size limit

```kotlin
fun buildPlaintext(kind: Kind, raw: RawNotification, parsed: ParsedNotification,
                   hideForApp: Boolean, nowMs: Long, cfg: SessionConfig): PlainEvent {
    val hidden = kind != Kind.REMOVED && (parsed.contentHidden || hideForApp)
    var title = if (hidden || kind == Kind.REMOVED) "" else parsed.title.takeCodePoints(cfg.maxTitleChars)
    var text  = if (hidden || kind == Kind.REMOVED) "" else parsed.text.takeCodePoints(cfg.maxTextChars)
    val app = (raw.appLabel ?: "").takeCodePoints(100)
    var event = PlainEvent(kind, raw.key, raw.pkg, app, title, text, nowMs, hidden)
    // Shrink text, then title, until the JSON fits the largest padding bucket.
    while (Wire.plaintextJson(event).utf8Size() > 8192) {
        if (text.isNotEmpty()) text = text.takeCodePoints(text.codePointCount() / 2)
        else if (title.isNotEmpty()) title = title.takeCodePoints(title.codePointCount() / 2)
        else error("event metadata alone exceeds 8192 bytes")   // key/pkg are bounded in practice
        event = event.copy(title = title, text = text)
    }
    return event
}
```

**Preconditions:** `raw.key`, `raw.pkg` non-empty.

**Postconditions:** `Wire.plaintextJson(result).utf8Size() <= 8192`; `hidden` ⇒ empty
title and text; `removed` ⇒ empty title and text and `hidden == false`; truncation never
splits a surrogate pair (code-point based).

**Loop invariants:** each iteration strictly reduces `text.length + title.length`, so the
loop terminates; `id`, `pkg`, `kind`, `ts`, `hidden` never change inside the loop.

### Parse a notification

```kotlin
fun NotificationParser.parse(raw: RawNotification): ParsedNotification {
    fun clean(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() }
    val msg = raw.lastMessage
    val title = clean(raw.conversationTitle) ?: clean(raw.title) ?: clean(raw.titleBig)
        ?: clean(msg?.sender) ?: ""
    val messageText = clean(msg?.text)?.let { t ->
        val sender = clean(msg?.sender)
        if (sender != null && sender != title) "$sender: $t" else t
    }
    val text = messageText
        ?: clean(raw.bigText)
        ?: clean(raw.text)
        ?: raw.textLines?.mapNotNull(::clean)?.takeIf { it.isNotEmpty() }?.joinToString("\n")
        ?: clean(raw.subText)
        ?: ""
    val noReadable = title.isEmpty() && text.isEmpty()
    val contentHidden = noReadable || raw.rankingSuspended == true
    return if (contentHidden) ParsedNotification("", "", true) else ParsedNotification(title, text, false)
}
```

**Preconditions:** none (every field may be null).

**Postconditions:** never throws; `contentHidden` ⇔ (no non-blank title/text candidate, or
ranking suspended); `contentHidden` ⇒ empty title and text.

**Open item:** rows 5–6 of `docs/android17-findings.md` (OTP SMS, E2E messaging) are not
tested on the S24. If the device delivers **masked** strings rather than empty extras,
this rule will forward the mask text as normal content. The parser rule must be revisited
after those rows are observed; no masking pattern is guessed here.

### Filter decision

```kotlin
fun EventFilter.decidePosted(raw: RawNotification, parsed: ParsedNotification,
                             f: FilterSnapshot, sent: SentKeys, nowMs: Long): Decision {
    if (raw.pkg == f.ownPackage) return Decision.Skip(SkipReason.OWN)
    if (raw.isOngoing) return Decision.Skip(SkipReason.ONGOING)
    if (raw.isForegroundService) return Decision.Skip(SkipReason.FOREGROUND_SERVICE)
    if (raw.isGroupSummary) return Decision.Skip(SkipReason.GROUP_SUMMARY)
    if (raw.pkg !in f.allowed) return Decision.Skip(SkipReason.NOT_ALLOWED)
    val kind = if (sent.contains(raw.key)) Kind.UPDATED else Kind.POSTED
    sent.add(raw.key)                                          // bounded LRU, keys only
    return Decision.Send(buildPlaintext(kind, raw, parsed, raw.pkg in f.hiddenPackages, nowMs, cfg))
}

fun EventFilter.decideRemoved(raw: RawNotification, f: FilterSnapshot,
                              sent: SentKeys, nowMs: Long): Decision {
    if (!sent.remove(raw.key)) return Decision.Skip(SkipReason.NOT_SENT_BEFORE)
    return Decision.Send(buildPlaintext(Kind.REMOVED, raw, EMPTY_PARSED, false, nowMs, cfg))
}
```

**Preconditions:** `f.allowed` is the current snapshot; `sent` belongs to the current
session (cleared when the session ends).

**Postconditions:** an event is produced only for allowed, non-own, non-ongoing,
non-FGS, non-summary notifications; `removed` is produced only for keys previously sent
in this session, so the browser never learns about apps outside the allow list.

### Send path and outbound queue

```kotlin
// Runs on sessionExecutor.
fun SessionController.submit(event: PlainEvent) {
    val s = session ?: return                          // no session: drop
    if (state != State.Live && state != State.Reconnecting) return
    val envelope = try { s.encryptor.encrypt(event) } catch (e: Exception) {
        dropped++; publishStatus(); return             // content never included in status
    }
    val frame = Wire.eventFrame(envelope)
    if (state == State.Live && socket.send(frame)) { lastEventAt = clock.now(); return }
    queue.addLast(frame)                               // already encrypted, seq fixed
    while (queue.size > config.queueMaxFrames) { queue.removeFirst(); dropped++ }  // browser shows a gap
}

fun SessionController.onReady(viewers: Int) {
    state = State.Live; reconnectAttempt = 0; graceDeadline = null
    while (queue.isNotEmpty()) {
        if (!socket.send(queue.first())) break         // transport failed again; keep rest
        queue.removeFirst()
    }
    publishStatus()
}
```

**Preconditions:** called on `sessionExecutor`.

**Postconditions:** frames reach the socket in strictly increasing `seq` order; at most
`queueMaxFrames` frames are held; every dropped frame increments `dropped`; queued frames
are ciphertext only and are discarded when the session ends.

**Loop invariants (flush):** frames already sent have smaller `seq` than every frame still
in the queue; the queue stays sorted by `seq`.

### Reconnect loop

```kotlin
fun SessionController.onTransportFailure() {
    if (state == State.Ended) return
    if (graceDeadline == null) graceDeadline = clock.now() + config.localGraceMs
    state = State.Reconnecting
    scheduleReconnect()
}

private fun scheduleReconnect() {
    val deadline = checkNotNull(graceDeadline)
    if (clock.now() >= deadline) return end(EndReason.PhoneOfflineTooLong)
    reconnectAttempt++
    val delay = minOf(Backoff.delay(reconnectAttempt, config.backoffBaseMs, config.backoffCapMs, random),
                      deadline - clock.now())
    executor.schedule(delay) { if (state == State.Reconnecting) socket = openSocket() }
}

fun SessionController.onNetworkAvailable() {        // NetworkCallback: retry now
    if (state == State.Reconnecting) { cancelScheduledReconnect(); socket = openSocket() }
}

object Backoff {
    // "Full jitter": uniform in [0, min(cap, base * 2^(attempt-1))].
    fun delay(attempt: Int, baseMs: Long, capMs: Long, random: SecureRandomSource): Long {
        val exp = baseMs shl (attempt - 1).coerceIn(0, 20)
        return random.nextLong(0, minOf(capMs, exp) + 1)
    }
}
```

**Preconditions:** a room exists (`session != null`).

**Postconditions:** the phone either reaches `Live` again with the same code, host token,
key, prefix and continuing `seq`, or ends before `localGraceMs` elapses; it never opens a
second room automatically.

**Loop invariants:** `0 <= delay <= min(capMs, deadline - now)`; `reconnectAttempt`
increases by one per scheduled attempt; `graceDeadline` is fixed for one outage and reset
on `ready`.

### Stop and wipe

```kotlin
fun SessionController.stop(reason: EndReason) {
    val s = session
    if (s != null && reason == EndReason.UserStopped) rooms.delete(s.code, s.hostToken)  // 404 = already gone
    end(reason)
}

private fun end(reason: EndReason) {
    socket?.close(); socket = null
    session?.encryptor?.destroy()           // eventsKey.fill(0)
    session = null
    queue.clear(); sentKeys.clear()
    state = State.Ended; endReason = reason
    publishStatus()                          // service stops itself on Ended
}
```

**Postconditions:** after `end`, no key, host token, queued frame or notification key is
referenced; `submit` becomes a no-op; a later `start` creates a new room.

### Secret policy and passphrase generation

```kotlin
fun SecretPolicy.validate(secret: CharArray): SecretCheck {
    val normalized = CryptoEngine.normalizeSecret(String(secret))
    if (normalized.codePointCount(0, normalized.length) < MIN_CODE_POINTS) return SecretCheck.TooShort
    if (normalized.lowercase() in COMMON_SECRETS) return SecretCheck.TooCommon   // bundled list
    if (normalized.codePoints().distinct().count() < 4) return SecretCheck.TooCommon  // "aaaaaaaaaa"
    return SecretCheck.Ok
}

fun PassphraseGenerator.generate(wordCount: Int = 5): String {
    require(wordCount >= 5 && words.size >= 7_776)       // ≥ 64 bits of entropy
    return (1..wordCount).joinToString("-") { words[random.nextInt(words.size)] }
}
```

**Postconditions:** `Ok` ⇒ ≥ 10 code points after NFKC and not in the common list;
generator output always passes `validate`. The secret itself is never altered (no trim or
lowercase in what is hashed, per protocol §2.1); lowercasing is only used for the
common-list lookup.

## Key Functions with Formal Specifications

| Function | Preconditions | Postconditions |
| --- | --- | --- |
| `SessionController.start(secret, ttl)` | `Idle`; access granted; valid secret and TTL | Exactly one `POST /api/rooms`; fresh salt and prefix; `seq` starts at 0; secret arrays wiped |
| `EventEncryptor.encrypt(e)` | not destroyed; plaintext ≤ 8192 B | `seq = prev + 1`; envelope decrypts to `e` with the browser/Node reference |
| `NotificationParser.parse(raw)` | none | total function; hidden ⇒ empty strings |
| `EventFilter.decidePosted/Removed` | current snapshot | only allowed packages produce events; removed only for previously sent keys |
| `buildPlaintext(...)` | non-empty key/pkg | JSON ≤ 8192 B; all 8 fields present |
| `SessionController.submit(e)` | on executor | sent in order, or queued (≤ 50), or counted as dropped |
| `Backoff.delay(n, base, cap)` | `n ≥ 1` | `0 ≤ d ≤ min(cap, base·2ⁿ⁻¹)` |
| `SessionController.stop(UserStopped)` | any | `DELETE` attempted with Bearer token; state `Ended`; key material wiped |
| `SecretPolicy.validate(s)` | none | `Ok` ⇒ ≥ 10 code points NFKC and not common |
| `FilterStore.setAllowed(pkg, b)` | `pkg` non-empty | only package names persisted |

## Example Usage

```kotlin
// JVM integration test (no device): Kotlin host -> real Node relay -> Node fake viewer.
val controller = SessionController(
    rooms = RoomClient(okHttp, baseUrl = "http://127.0.0.1:${port}"),   // test-only loopback
    socketFactory = { l -> MirrorSocket(okHttp, "ws://127.0.0.1:${port}/ws", l) },
    clock = SystemClock, random = JcaRandom(), executor = SerialExecutor(),
    onStatus = statuses::add,
)
controller.start("correct-horse-battery-staple".toCharArray(), ttlSeconds = 3600)
awaitStatus { it.state == "live" }
val code = controller.status.code!!
// Start server/tools/fake-viewer.mjs --code $code --secret ... and wait for its ready.
controller.submit(PlainEvent(Kind.POSTED, "0|com.example|1|null|10001", "com.example",
    "Example", "Hello", "Synthetic test text", System.currentTimeMillis(), hidden = false))
assertViewerPrinted("Hello")
controller.stop()
awaitStatus { it.state == "ended" && it.endReason == "UserStopped" }
```

The loopback `http`/`ws` URLs exist only in the JVM test harness. The app's
`RoomClient`/`MirrorSocket` constructors reject non-`https`/`wss` URLs in release and debug
app builds (`usesCleartextTraffic=false`, network security config without cleartext).

```kotlin
// Listener path inside MirrorListenerService.
override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
    val controller = SessionRegistry.activeController() ?: return
    try {
        val raw = RawNotification.from(sbn, rankingMap, labelFor(sbn.packageName))
        val parsed = NotificationParser.parse(raw)
        when (val d = EventFilter.decidePosted(raw, parsed, filters.snapshot(), controller.sentKeys, now())) {
            is Decision.Send -> controller.submitAsync(d.event)
            is Decision.Skip -> Unit
        }
    } catch (t: Throwable) {
        controller.reportListenerError(t.javaClass.simpleName)   // class name only
    }
}
```

## Correctness Properties

Each property is universally quantified and maps to automated tests unless marked
"device".

### Property 1: Crypto interop

For all `PlainEvent e`, codes `c`, secrets `s` and salts: the envelope
from `EventEncryptor(c, eventsKey(s, salt), prefix).encrypt(e)` decrypts with the Node
reference (`server/tools/demo-crypto.mjs`) to JSON equal to `e`. The shared vectors in
`shared/crypto-vectors.json` pass on the JVM **and on an Android device/emulator**
(instrumented test), because Android's `PBKDF2WithHmacSHA256` password-to-bytes
conversion must be confirmed to be UTF-8 for non-ASCII secrets.

**Validates: Requirements 4.2, 4.3, 8.9, 9.3, 9.5, 9.8, 9.9, 9.10**

### Property 2: Sequence

For every session and every sequence of `n` successful `encrypt` calls,
the emitted `seq` values are exactly `1..n` and all nonces are distinct.

**Validates: Requirements 9.1, 9.2, 9.6**

### Property 3: No nonce reuse across sessions

For any two sessions, the salt (and therefore
`eventsKey`) is freshly random; a session is never resumed after `Ended` or process
death, so `(eventsKey, nonce)` pairs never repeat.

**Validates: Requirements 4.1, 4.5, 4.14, 12.7, 16.5, 16.6**

### Property 4: Size

For all `RawNotification` inputs (arbitrary Unicode, any length),
`buildPlaintext` produces JSON ≤ 8192 UTF-8 bytes containing all 8 fields, and the
padded length is one of `256, 512, 1024, 2048, 4096, 8192`.

**Validates: Requirements 7.8, 8.1, 8.3, 8.4, 8.5, 9.4**

### Property 5: Hidden

For all events, `hidden ⇒ title == "" ∧ text == ""`; for all raw inputs with
no non-blank text fields or `rankingSuspended == true`, `hidden == true` and the event
is still sent (if the app is allowed).

**Validates: Requirements 6.9, 7.5, 7.6, 7.7, 8.7**

### Property 6: Filter

For all notifications, an event is sent only if `pkg ∈ allowed`,
`pkg ≠ ownPackage`, and the notification is not ongoing, FGS or a group summary. With an
empty allow list, nothing is sent.

**Validates: Requirements 6.2, 6.4, 6.5, 6.6, 6.7, 6.8, 6.12**

### Property 7: Removal

`removed` is sent for key `k` only if a `posted`/`updated` for `k` was sent
earlier in the same session; `removed` events carry empty title/text.

**Validates: Requirements 7.9, 8.8, 10.4, 10.5**

### Property 8: Kind

While a key is in `Sent_Keys`, a sent event for it is `updated`; otherwise it is
`posted`. So the first sent event for a key in a session is `posted`, and a key evicted
from the 1,000-entry LRU and posted again is `posted` again (Requirement 10.7).

**Validates: Requirements 10.1, 10.2, 10.3, 10.6, 10.7, 10.8**

### Property 9: Ordering

For any interleaving of submits and transport failures, frames written to
the socket have strictly increasing `seq`; the queue never exceeds 50 frames; frames
lost to overflow are counted in `droppedCount`.

**Validates: Requirements 11.2, 11.3, 11.4, 11.5, 11.6, 11.7**

### Property 10: Reconnect bound

For any outage, the phone either returns to `Live` with the same
room or reaches `Ended` within `localGraceMs` (110 s); it never creates a room by
itself.

**Validates: Requirements 4.16, 12.1, 12.4, 12.5, 12.6, 12.7**

### Property 11: Backoff

For all `n ≥ 1`, `0 ≤ Backoff.delay(n) ≤ min(cap, base·2ⁿ⁻¹)`.

**Validates: Requirements 12.2**

### Property 12: Secret policy

For all strings, `validate == Ok ⇒` NFKC code-point length ≥ 10 and not
common; for all generator outputs, `validate == Ok`.

**Validates: Requirements 2.1, 2.2, 2.3, 2.4, 2.7, 2.8, 2.14**

### Property 13: Secrecy of status and storage

For all status snapshots and all persisted
preferences, none contains the secret, any key, the host token, or notification fields.
(Test: run a session with marker strings as secret/title/text and scan status maps,
SharedPreferences XML and captured logcat for the markers.)

**Validates: Requirements 2.13, 4.17, 17.1, 17.2, 17.3, 17.4, 17.5, 17.8, 19.2**

### Property 14: Parser totality

For all `RawNotification` values (any nulls), `parse` returns without
throwing.

**Validates: Requirements 7.10**

### Property 15: Server close is final

For every `closed(reason)` or `error(invalid_code |
unauthorized | replaced)`, the controller ends and makes no further connection attempt.

**Validates: Requirements 12.7, 13.4, 13.5, 13.6, 13.7, 13.10, 13.12**

### Property 16: Device (manual)

On the S24: real notifications from allowed apps appear in the
browser within about 1 s on a normal network; dismissing on the phone removes/greys
them in the browser; the session survives screen-off for at least 1 hour (OQ-4).

**Validates: Requirements 16.9, 16.12, 21.1, 21.2, 21.3**

## Error Handling

| Scenario | Condition | Response | Recovery |
| --- | --- | --- | --- |
| Notification access missing | `start` while listener not granted, or access revoked during a session | `start` returns `listener_not_granted`; during a session `onListenerDisconnected` shows "Notification access lost" and calls `requestRebind` | User re-enables access; session keeps running and resumes events if rebind succeeds |
| Weak secret | `validate` fails | Inline message (too short / too common), Connect disabled | User edits or generates a passphrase |
| Derivation slow | PBKDF2 on a weak device | Progress indicator, Cancel | Cancel returns to Connect; no room created |
| Room creation fails | 400, 429, network error | `Ended(CreateFailed / RateLimited)` with plain text | Retry later; nothing to clean up |
| Network drop | WebSocket failure | `Reconnecting(n)`, events queued (≤ 50) | Backoff + network callback; ends after 110 s |
| Server restart | `closed(shutdown)` or `invalid_code` on reconnect | `Ended(ServerShutdown / InvalidCode)` | One tap "Start new session" (HLD §12) |
| TTL / pairing window / idle | `closed(expired / idle)` | `Ended` with reason | Start new session |
| Another host took over | `error(replaced)` | `Ended(Replaced)` | Start new session |
| Event rate limited | `error(rate_limited)` | `droppedCount++` | Continues |
| Oversized notification | JSON still > 8192 after metadata | Event dropped, `droppedCount++` | Continues |
| Listener exception | Any throwable in a callback | Caught; status shows class name only | Continues with next notification |
| FGS timeout | `Service.onTimeout` (API 35+) | `Ended(FgsTimeout)`, `stopSelf` within the allowed time | Start new session; indicates OQ-4 type is wrong |
| Process killed | OEM/system kill | Nothing can run; server closes room after 2 min grace; browser sees `closed(disconnected)` | App opens to Idle; Phase 3 battery help reduces this |
| Disconnect while offline | `DELETE` fails | Local wipe still happens | Server closes the room after grace |

## Testing Strategy

### Unit testing (JVM, `android/android/app/src/test`)

- `CryptoVectorsTest` reused against `shared/crypto-vectors.json`.
- `EventEncryptor`: round trip with Node-compatible decryption, `seq` and nonce layout,
  no `seq` advance on exception, destroy wipes key.
- `NotificationParser`: fixtures built from the capture-test field list (synthetic text
  only): plain, big text, inbox lines, MessagingStyle, all-null, blank strings, suspended.
- `EventFilter`: own, ongoing, FGS, summary, not allowed, posted→updated→removed, removed of
  unknown key.
- `SessionController` with fake `RoomClient`/`MirrorSocket`/clock: every state-machine
  transition, server messages table, queue overflow, grace deadline, stop/wipe.
- `SecretPolicy`, `PassphraseGenerator`, `Backoff`, `Wire` (JSON escaping of control
  characters and non-BMP text).

`org.json` is used at runtime (part of Android); JVM unit tests add the `org.json:json`
artifact as a test dependency because the Android stub throws on the JVM.

### Property-based testing

**Property test library**: Kotest property module (`io.kotest:kotest-property`) used from
JUnit tests. The version and its compatibility with the pinned JUnit 6 / Kotlin 2.5 must be
checked during implementation (HLD §16.1 rule 5); if incompatible, jqwik is the fallback.

Properties 2, 4, 5, 6, 7, 8, 9, 11, 12 and 14 are property tests with generated inputs
(arbitrary Unicode strings including surrogate pairs and control characters, random
interleavings of submit/failure/ready).

### Integration testing

- **JVM host → real relay → fake viewer** (Example Usage above): starts the built Node
  server on loopback, drives `SessionController`, and decrypts with
  `server/tools/fake-viewer.mjs`. Covers pairing, live events, phone reconnect within
  grace, `DELETE` on stop, server restart → `Ended`.
- **Browser E2E reuse**: run `server/test/browser-e2e.mjs`-style checks with the Kotlin host
  instead of `fake-phone.mjs` (stretch goal).
- **Instrumented test** (emulator API 37 and one older API level): shared vectors on
  Android's crypto providers (property 1), listener receives a self-posted notification
  from a helper test app, FGS starts with the chosen type.

### Device testing (S24, Android 17), manual

The HLD §16.8 checklist plus the open rows of `docs/android17-findings.md`. Results are
recorded without real notification content. Until done, every report must say
"not tested on a device".

### CI

Add jobs: Flutter analyze/test, Android `assembleDebug lintDebug testDebugUnitTest`, the
JVM integration test against the Node relay, and the existing capture-test build/lint.

## Performance Considerations

- PBKDF2 at 600,000 iterations: measure on the S24 and a mid-range phone; target a few
  seconds at most. The iteration count is stored per room (`kdf.iter`), so it can be tuned
  within server bounds (100,000–2,000,000) without a protocol change. The browser cost
  matters too: the laptop pays the same derivation.
- Per event: one AES-GCM over ≤ 8 KB plus JSON, negligible on the phone.
- Traffic: notification bursts are bounded by the server's 120 frames/s per room; the phone
  does not coalesce updates in the MVP. If a chatty app causes `rate_limited`, add
  per-key coalescing later.
- Battery: one WebSocket with OkHttp transport pings every 25 s and a JSON ping every 60 s
  (OQ-2). Measure drain during the 1-hour screen-off test.

## Security Considerations

- **End-to-end**: all notification fields, including the package and app label, are inside
  the ciphertext (protocol §2.5). The server sees timing and padded size only.
- **Secret handling**: entered on a `FLAG_SECURE` screen, passed to Kotlin once, never sent
  to the server, never stored, never put in an `Intent`, wiped from `CharArray`/`ByteArray`
  buffers after derivation (best effort; JVM and Dart strings cannot be wiped).
- **Offline guessing** (HLD §7.1): mitigated by the 10-character minimum, the common-secret
  list, the generator, the server code, the 10-minute pairing window and server rate
  limits. See OQ-1 for the trade-off with short codes/secrets.
- **Transport**: `https`/`wss` only, `usesCleartextTraffic=false`, network security config
  without cleartext. Base URL is a build-time constant; no user-entered server URL in v1.
- **Host token**: memory only; sent only in `hello` and the `DELETE` Authorization header.
- **Visible indicator**: the FGS notification always shows that mirroring is on, the code,
  the viewer count and Disconnect. A rise in viewers the user did not expect is visible.
- **Least data**: allow list empty by default; banking/messaging never pre-selected;
  per-app hidden mode reserved in the filter; feed never persisted anywhere.
- **No logging** of content, secrets, keys, codes (beyond a short prefix) or tokens, in
  debug builds too; listener errors are reported as class names only.
- **Backups**: `allowBackup="false"` and data-extraction exclusions, as in the capture test.
- **Sideloaded APK on Android 13+**: Notification Access may be blocked by "restricted
  settings" until the user allows it from the app info page. Onboarding explains this. The
  exact flow on the S24 is unverified.

## Implementation notes (differences from the sketches above)

The code follows this design. Where the pseudocode above was only a sketch, the code does
the following:

- `buildPlaintext` returns `BuildResult.Built(event)` or `BuildResult.Oversized` instead of
  throwing, and `Decision` has a third case, `Decision.Oversized`. The controller counts
  one drop for it (tasks.md Notes, "oversized events counted twice").
- `SessionConfig` also holds `pairingWindowMs = 600_000` (OQ-3), `maxAppChars = 100` and
  `maxPlaintextBytes = 8192`.
- `SessionController` takes `RoomApi` and `HostSocketFactory` providers. They are
  constructed at each start, so a rejected relay URL ends the start with `CreateFailed`
  instead of crashing (Requirement 18.3). `HostSocket` is the interface that `MirrorSocket`
  implements, and tests fake it.
- The listener calls `onNotificationPosted(raw, parsed, filters)` and
  `onNotificationRemoved(raw)` on the controller. Filtering runs on the session executor,
  so `Sent_Keys` is never touched from two threads.
- OkHttp 5.5.1 fails a WebSocket when a ping is not answered before the next ping
  (`RealWebSocket.writePingFrame`), so there is no separate pong watchdog (Req 14.6).
- The foreground service type is `specialUse` (OQ-4). The sources are in
  `docs/decisions.md`. It is not tested on a device.
- `start` checks its rejections in this order: `already_running`, `invalid_ttl`,
  `invalid_secret`, then `listener_not_granted`.

## Scope

| In this spec (Phase 2 MVP) | Deferred |
| --- | --- |
| Flutter project, onboarding, permission guidance | Samsung/OEM sleeping-apps and battery help screen, battery-exemption prompt (Phase 3) |
| Connect: TTL, secret policy, passphrase generator | Per-app "hide content" UI (Phase 4; filter already supports it) |
| Foreground `SessionService` with Disconnect action | QR / link pairing (OQ-1 option D) |
| `MirrorListenerService`, parser, filter, allow-list UI | Browser actions (dismiss), replies |
| `SessionController`, encryptor, OkHttp REST + WebSocket, reconnect, queue | PAKE |
| Unit, property, JVM integration and instrumented tests; CI jobs | Play Store distribution |

The foreground service and allow list come forward from Phases 3/4 because the MVP is not
usable without them: without the service the session dies when the UI closes, and the
HLD's safe default (nothing selected) means nothing would be mirrored.

## Dependencies

| Dependency | Use | Notes |
| --- | --- | --- |
| Flutter stable (Dart) | UI | Look up the current stable version when scaffolding; pin it |
| Android SDK, `compileSdk`/`targetSdk` 37 | Platform | Same as the capture test; re-read Android 17 behaviour changes before release |
| AGP / Gradle / Kotlin / JDK 21 | Build | Align with the capture test's pinned AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0 where Flutter's Gradle plugin allows; verify compatibility |
| OkHttp | REST + WebSocket | Pin the current stable version from official sources |
| `org.json` | JSON | Built into Android; `org.json:json` only as a JVM test dependency |
| `shared/kotlin` `CryptoEngine.kt` | Crypto | Compiled from the shared source; JCA only, no extra crypto library |
| Kotest property (test only) | Property tests | Verify compatibility; jqwik as fallback |
| Word list for the passphrase generator (≥ 7,776 words, e.g. EFF large list) | Generator | Check the licence (EFF list is CC BY 3.0) and add attribution |
| Existing relay `server/` and web client `web/` | Contract | No wire change; one documentation fix (`replaced` error code) |

`minSdk`: the HLD says 26. `CryptoEngine` uses `java.util.Base64` (API 26+), which fits.
Behaviour is branched for API 28 (`Ranking.isSuspended`), 29 (`startForeground` with a
type), 33 (`POST_NOTIFICATIONS`, restricted settings), 34 (FGS type permissions) and 35
(`onTimeout`). Older-version behaviour (API 26–29) is untested until the compatibility
tests in HLD §13 item 4 are run.
