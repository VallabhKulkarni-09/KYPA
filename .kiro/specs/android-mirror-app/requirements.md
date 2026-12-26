# Requirements Document

## Introduction

The user keeps an Android phone in another room and wants to read its notifications,
read-only, in a laptop browser. The relay server (`server/`) and the web client (`web/`)
already exist. This document covers the missing **Android product app** (HLD Phase 2 MVP
plus the foreground service and allow list from Phases 3/4 that the MVP needs).

The app creates a room on the relay, derives keys from a user secret, listens to
notifications from apps the user allowed, encrypts each one end to end and streams it to the
relay as a v1 `event` envelope. The user then opens the website on the laptop, types the
code and the secret, and reads the feed.

These requirements are derived from `.kiro/specs/android-mirror-app/design.md`. The wire
and cryptographic formats are fixed by `shared/protocol.md` v1 and are **not changed** by
this feature. Where the design has an open question, the requirement uses the design's
default and points to the open question below.

Criteria marked **[S24]** depend on device behaviour (Samsung Galaxy S24, Android 17) and
must be verified on that device before they count as met. Until then, every report must
say "not tested on a device".

## Open Questions (not decided by this document)

The product owner has not answered these. The requirements below use the defaults shown.
Changing an answer may change the listed requirements.

| ID | Question | Default used here | Affected requirements |
| --- | --- | --- | --- |
| OQ-1 | User-chosen short code and short secret (e.g. code `mnbvc`, secret `12345`) instead of a server code and strong secret. Options A–E in the design. | Option A: server-allocated 8-character code, secret ≥ 10 code points after NFKC, common secrets rejected, passphrase generator. A 5-character secret is not acceptable under any option except PAKE (E). | 2, 4 |
| OQ-2 | Idle timeout vs a quiet phone: the server closes a room after 30 minutes without client JSON activity. | The phone sends a JSON `ping` every 60 s while connected, so the room lives until its TTL. No server change. | 14 |
| OQ-3 | Pairing window: a room with no viewer closes after 10 minutes (server `pairingWindowMs`). | 10 minutes, taken from server configuration; the phone shows a countdown. | 5 |
| OQ-4 | Foreground service type. `dataSync` has a 6 h per 24 h limit on Android 15+, which conflicts with the 8 h default and 24 h option. | Leading candidate `specialUse`; the type must be re-checked against official Android docs during implementation and verified on the S24. | 16, 21 |

## Glossary

- **Mirror_App**: The Android product app described here (Flutter UI plus Kotlin native layer), one process.
- **Flutter_UI**: The Dart user interface of the Mirror_App. Sends commands and renders status only.
- **Native_Layer**: The Kotlin part of the Mirror_App that holds the Secret, keys, sequence counter, sockets, listener and foreground service.
- **Mirror_Plugin**: The Kotlin bridge between Flutter_UI and Native_Layer (method channel `nm/control`, event channel `nm/status`).
- **Session_Service**: The Android foreground service that keeps the process alive during a Session and owns the Session_Controller.
- **Session_Controller**: The pure-Kotlin session state machine, outbound queue and send path.
- **Event_Encryptor**: The component that turns a Plain_Event into an Envelope; sole owner of the Events_Key, Nonce_Prefix and Last_Seq.
- **Listener_Service**: The Mirror_App's `NotificationListenerService`.
- **Notification_Parser**: The pure-Kotlin component that picks the title and text of a Raw_Notification and decides whether content is hidden.
- **Event_Filter**: The pure-Kotlin component that decides whether a notification is sent and builds the Plain_Event.
- **Filter_Store**: The persisted store of the Allow_List and Hidden_Packages (package names only).
- **Room_Client**: The HTTPS client for `POST /api/rooms` and `DELETE /api/rooms/:code`.
- **Mirror_Socket**: The WSS client for `/ws` with role `host`.
- **Secret_Policy**: The component that validates a Secret.
- **Passphrase_Generator**: The component that generates random word passphrases.
- **Settings_Intents**: The component that opens Android settings screens with fallbacks.
- **Relay**: The existing relay server in `server/`.
- **Web_Client**: The existing browser client in `web/`.
- **Room**: A relay room created by `POST /api/rooms`, identified by a Code.
- **Session**: One Room's lifetime on the phone, from start to Ended. A Session is never resumed.
- **Code**: The 8-character room code allocated by the Relay (wire form, no hyphen).
- **Display_Code**: The Code shown as `XXXX-XXXX`.
- **Secret**: The user-entered or generated passphrase. Normalised with NFKC per protocol §2.1.
- **Common_Secret_List**: A bundled list of common passwords and passphrases.
- **Salt**: 16 random bytes per Session (protocol §2.2).
- **Master_Key, Check_Key, Events_Key**: Keys derived per protocol §2.2.
- **Check_Value**: The `check` field built per protocol §2.4.
- **Host_Token**: The token returned by `POST /api/rooms`, kept in memory only.
- **Nonce_Prefix**: 4 random bytes per Session used in event nonces (protocol §2.5).
- **Last_Seq**: The `seq` of the last successfully encrypted event in the Session; 0 at start.
- **Raw_Notification**: An in-memory snapshot of the fields of one Android notification.
- **Plain_Event**: The plaintext JSON object of protocol §2.5 (`kind`, `id`, `pkg`, `app`, `title`, `text`, `ts`, `hidden`).
- **Envelope**: The v1 event envelope `{v, seq, nonce, ct}` of protocol §2.5.
- **Allow_List**: The set of package names the user allowed to be mirrored.
- **Hidden_Packages**: The set of package names whose content is always sent as hidden (Phase 4 UI; filter support now).
- **Sent_Keys**: The per-Session bounded set of notification keys already sent.
- **Outbound_Queue**: The per-Session queue of encrypted event frames waiting for a connected socket.
- **Dropped_Count**: The per-Session count of events that were not delivered to the Relay.
- **Status_Snapshot**: The status map emitted on `nm/status`.
- **Grace_Deadline**: The local reconnect deadline, 110 s after a transport failure starts an outage.
- **Pairing_Window**: The server-configured time a Room may exist with no viewer (default 10 minutes).
- **S24**: The Samsung Galaxy S24 test device running Android 17.
- **Session_State**: The state of the Session held by the Session_Controller and reported in the Status_Snapshot. One of Idle, Deriving, CreatingRoom, Connecting, Live, Reconnecting, Ended.
- **Idle**: Session_State when no Session exists (app start, or after process death).
- **Deriving**: Session_State while the Master_Key, Check_Key, Events_Key and Check_Value are being derived or built.
- **CreatingRoom**: Session_State while the `POST /api/rooms` request is in flight.
- **Connecting**: Session_State after `201 Created` while the Mirror_Socket is opening and `ready` has not yet been received.
- **Live**: Session_State while the Mirror_Socket is open and `ready` has been received.
- **Reconnecting**: Session_State after a transport failure, until `ready` is received again or the Grace_Deadline passes.
- **Ended**: Terminal Session_State. A Session in Ended is never resumed.
- **End_Reason**: The reason recorded when a Session enters Ended (`Cancelled`, `RateLimited`, `CreateFailed`, `UserStopped`, `PhoneOfflineTooLong`, `ServerExpired`, `ServerDisconnected`, `ServerIdle`, `ServerLimit`, `ServerShutdown`, `InvalidCode`, `Unauthorized`, `Replaced`, `InternalError`, `FgsTimeout`, `ServiceDestroyed`).
- **CI pipeline**: The GitHub Actions workflow in `.github/workflows/ci.yml`.
- **JVM integration test**: The JVM test that drives the Session_Controller against the real Relay on loopback.
- **Instrumented test**: The Android test that runs on an emulator or device.
- **Device test report**: The written report of manual verification on the S24 and other devices.

## Requirements

### Requirement 1: Onboarding and Notification Access

**User Story:** As the phone owner, I want the app to explain what it sends and help me grant Notification Access, so that I can set it up without guessing what happens to my notifications.

#### Acceptance Criteria

1. WHEN the Flutter_UI shows the welcome screen, THE Flutter_UI SHALL show text that names every Plain_Event field sent (app name, package name, title, text, posting time, and the hidden flag), states that the Relay cannot read the notification content, and states that a person who knows the Code can attempt to guess the Secret offline.
2. WHEN the welcome screen becomes visible, including when the user returns to the Mirror_App from a settings screen, THE Flutter_UI SHALL read the permission state through the Mirror_Plugin `getPermissions` method and display, within 1 second, whether Notification Access is granted to the Listener_Service as one of exactly two states: granted or not granted.
3. WHEN the user taps the open-settings button, THE Settings_Intents SHALL open the notification listener settings screen (`Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`), and the Mirror_Plugin `openListenerSettings` method SHALL return `true`.
4. IF the notification listener settings screen cannot be resolved, THEN THE Settings_Intents SHALL open the Mirror_App details page instead, and the Mirror_Plugin `openListenerSettings` method SHALL return `true`.
5. IF neither the notification listener settings screen nor the Mirror_App details page can be resolved, THEN THE Settings_Intents SHALL open the system settings screen (`Settings.ACTION_SETTINGS`), and the Mirror_Plugin `openListenerSettings` method SHALL return `true`.
6. IF none of the notification listener settings screen, the Mirror_App details page and the system settings screen can be resolved, THEN THE Mirror_Plugin `openListenerSettings` method SHALL return `false`, and THE Flutter_UI SHALL show a message telling the user to open Notification Access in system settings manually, while the welcome screen stays open.
7. WHILE the device runs Android 13 (API 33) or later, THE Flutter_UI SHALL show, on the welcome screen, guidance that explains how to allow restricted settings for a sideloaded APK from the Mirror_App info page. **[S24]** (the exact flow is unverified)
8. WHILE the device runs Android 12L (API 32) or earlier, THE Flutter_UI SHALL NOT show the restricted-settings guidance.
9. WHILE the device runs Android 13 (API 33) or later, WHEN the welcome screen is shown and `getPermissions` reports `postNotificationsGranted` as false, THE Mirror_App SHALL request the `POST_NOTIFICATIONS` permission once per welcome screen display.
10. IF the user denies the `POST_NOTIFICATIONS` permission, THEN THE Flutter_UI SHALL keep onboarding usable, SHALL NOT block the Notification Access steps or `start`, and SHALL show text stating that the Session_Service notification may not be visible.
11. IF the Flutter_UI calls `start` while Notification Access is not granted, THEN THE Mirror_Plugin SHALL reject the call with error `listener_not_granted`, SHALL NOT create a Room, derive keys or start the Session_Service, and THE Flutter_UI SHALL show the not-granted state and the open-settings button.

### Requirement 2: Secret Entry and Policy

**User Story:** As the phone owner, I want the app to require a strong secret and offer to generate one, so that someone who learns the code cannot guess my secret.

(Default for OQ-1.)

#### Acceptance Criteria

1. WHEN the Secret_Policy validates a Secret whose NFKC-normalised form has fewer than 10 Unicode code points (including the empty Secret), THE Secret_Policy SHALL return `TooShort` without evaluating criteria 2 and 3.
2. WHEN the Secret_Policy validates a Secret whose NFKC-normalised form has at least 10 code points and whose lowercase NFKC-normalised form exactly matches an entry of the Common_Secret_List, THE Secret_Policy SHALL return `TooCommon`.
3. WHEN the Secret_Policy validates a Secret whose NFKC-normalised form has at least 10 code points and fewer than 4 distinct code points, THE Secret_Policy SHALL return `TooCommon`.
4. WHEN the Secret_Policy validates a Secret whose NFKC-normalised form has at least 10 code points and at least 4 distinct code points, and whose lowercase form is absent from the Common_Secret_List, THE Secret_Policy SHALL return `Ok`.
5. THE Session_Controller SHALL derive keys from the NFKC-normalised Secret without trimming whitespace or changing letter case (protocol §2.1), so that two Secrets differing only in case or in leading/trailing whitespace produce different Master_Keys.
6. WHILE the Secret_Policy returns `TooShort` or `TooCommon` for the current content of the Secret text field, THE Flutter_UI SHALL display an inline message naming that reason (too short or too common) and SHALL keep the Connect button disabled, re-evaluating the policy on every change to the field.
7. WHEN the user taps "Generate passphrase", THE Passphrase_Generator SHALL return exactly 5 words joined by single `-` characters, each word chosen independently with `SecureRandom` from a bundled list of at least 7,776 unique entries, and THE Flutter_UI SHALL place the returned passphrase in the Secret text field, replacing its previous content.
8. WHEN the Passphrase_Generator produces a passphrase, THE Secret_Policy SHALL return `Ok` for that passphrase.
9. THE Flutter_UI SHALL display the Secret entry screen with `FLAG_SECURE` set, so that screenshots and screen recordings of that screen show no Secret content.
10. WHEN the Flutter_UI passes the Secret to the Native_Layer in the `start` call, THE Flutter_UI SHALL clear the Secret text field.
11. THE Mirror_App SHALL display the licence attribution of the bundled word list on a screen reachable from the Flutter_UI.
12. IF the `start` call receives a Secret for which the Secret_Policy does not return `Ok`, THEN THE Mirror_Plugin SHALL return the `invalid_secret` error, and THE Mirror_App SHALL not start the Session_Service, derive keys or send a `POST /api/rooms` request.
13. THE Mirror_App SHALL not write the Secret to persistent storage, logs or an `Intent`, and SHALL not send the Secret to the Relay.
14. THE bundled word list SHALL contain no entry that includes the `-` character, so that a generated passphrase splits on `-` into exactly 5 list entries.

### Requirement 3: Session Lifetime Selection

**User Story:** As the phone owner, I want to pick how long the session lasts, so that mirroring stops on its own after my working day.

#### Acceptance Criteria

1. WHEN the Flutter_UI shows the Connect screen, THE Flutter_UI SHALL offer exactly three session lifetimes, labelled 1 hour, 8 hours and 24 hours, with exactly one lifetime selected at any time and 8 hours selected each time the Connect screen is opened.
2. WHEN the user taps Connect, THE Flutter_UI SHALL call `start` with `ttlSeconds` equal to 3600 for 1 hour, 28800 for 8 hours or 86400 for 24 hours, matching the lifetime selected at the moment of the tap.
3. WHEN the Mirror_Plugin accepts a `start` call, THE Room_Client SHALL send the received `ttlSeconds` value unchanged in the `POST /api/rooms` request for that Session.
4. IF the Flutter_UI calls `start` with a `ttlSeconds` value that is missing, not an integer, or an integer outside {3600, 28800, 86400}, THEN THE Mirror_Plugin SHALL reject the call with error `invalid_ttl`.
5. IF the Flutter_UI calls `start` while a Session is in a state other than Idle or Ended, THEN THE Mirror_Plugin SHALL reject the call with error `already_running` and leave the running Session, its state and its `ttlSeconds` unchanged.
6. IF the Flutter_UI calls `start` with a Secret for which the Secret_Policy does not return `Ok`, THEN THE Mirror_Plugin SHALL reject the call with error `invalid_secret`.
7. IF a `start` call meets more than one rejection condition in criteria 4 to 6, THEN THE Mirror_Plugin SHALL return exactly one error, chosen in the order `already_running`, then `invalid_ttl`, then `invalid_secret`.
8. IF the Mirror_Plugin rejects a `start` call with `invalid_ttl`, `already_running` or `invalid_secret`, THEN THE Mirror_Plugin SHALL return the error before starting the Session_Service, deriving any key or sending any `POST /api/rooms` request, and the Flutter_UI SHALL keep the selected lifetime, show a message indicating the rejection cause, and stay on the Connect screen.

### Requirement 4: Room Creation and Key Derivation

**User Story:** As the phone owner, I want the phone to create a room and derive keys from my secret, so that only a browser that knows the secret can read my notifications.

#### Acceptance Criteria

1. WHEN the user taps Connect with a Secret that Secret_Policy accepts and a lifetime of 3600, 28800 or 86400 seconds, THE Session_Controller SHALL set the Session state to `Deriving`, generate a new 16-byte Salt with `SecureRandom`, and derive a 32-byte Master_Key with PBKDF2-HMAC-SHA256 over the NFKC-normalised UTF-8 bytes of the Secret using 600,000 iterations (protocol §2.1, §2.2).
2. WHEN the Master_Key is derived, THE Session_Controller SHALL derive a 32-byte Check_Key and a 32-byte Events_Key with HKDF-SHA256 using an HKDF salt of 32 zero bytes and the info labels `nm-check-v1` and `nm-events-v1` respectively (protocol §2.2).
3. WHEN the Check_Key is derived, THE Session_Controller SHALL build the Check_Value by encrypting the 11 UTF-8 bytes `nm-check-v1` with AES-256-GCM under the Check_Key, a new 12-byte nonce from `SecureRandom` and AAD `nm1|check`, encoded as 39 bytes (nonce || ciphertext || tag) in unpadded base64url of 52 characters (protocol §2.4).
4. WHEN the Check_Value is built, THE Session_Controller SHALL set the Session state to `CreatingRoom`, and THE Room_Client SHALL send exactly one `POST /api/rooms` request containing `kdf` (`alg` `PBKDF2-HMAC-SHA256`, `iter` 600000), `salt` (the 16-byte Salt in unpadded base64url), `check` (the Check_Value) and `ttlSeconds` (the lifetime the user selected).
5. WHEN the Relay returns `201 Created` with a Code of 8 characters from the protocol code alphabet and a non-empty Host_Token, THE Session_Controller SHALL generate a new 4-byte Nonce_Prefix with `SecureRandom`, set Last_Seq to 0, set the Session state to `Connecting`, and open the Mirror_Socket with a `hello` message of role `host` carrying that Code and Host_Token.
6. THE Session_Controller SHALL run key derivation, Check_Value construction and the `POST /api/rooms` call outside the Android main thread.
7. WHILE the Session state is `Deriving`, THE Flutter_UI SHALL show a progress indicator and a Cancel button, and SHALL keep the Connect button disabled.
8. WHEN the user taps Cancel while the Session state is `Deriving`, THE Session_Controller SHALL send no `POST /api/rooms` request, SHALL end the Session with reason `Cancelled` no later than the completion of the in-progress derivation step, and SHALL zero-fill any Check_Key and Events_Key derived so far.
9. IF `POST /api/rooms` returns status 429, THEN THE Session_Controller SHALL end the Session with reason `RateLimited`, and THE Flutter_UI SHALL show the Ended screen with that reason and a "Start new session" action.
10. IF `POST /api/rooms` returns status 400, returns any status other than 201 or 429, fails with a network error, or receives no complete response within 15 seconds of the request being sent, THEN THE Session_Controller SHALL end the Session with reason `CreateFailed`, and THE Flutter_UI SHALL show the Ended screen with that reason and a "Start new session" action.
11. WHEN the start procedure finishes on any path (success, cancel or failure), THE Session_Controller SHALL zero-fill the Secret character array and the Master_Key byte array.
12. WHEN the Check_Value is built, THE Session_Controller SHALL zero-fill the Check_Key.
13. IF room creation fails with reason `RateLimited` or `CreateFailed`, THEN THE Session_Controller SHALL zero-fill the Events_Key and hold no reference to the Salt, Events_Key or Host_Token.
14. WHEN a new Session starts, THE Session_Controller SHALL use a Salt, Check_Value nonce, Events_Key and Nonce_Prefix newly drawn or derived for that Session (never reused from an earlier Session) and start Last_Seq at 0.
15. IF the Relay returns `201 Created` with a missing Code, a Code that is not 8 characters from the protocol code alphabet, or a missing or empty Host_Token, THEN THE Session_Controller SHALL not open the Mirror_Socket and SHALL end the Session with reason `CreateFailed`.
16. IF room creation fails for any reason, THEN THE Session_Controller SHALL not retry `POST /api/rooms` automatically, so that at most one room is created per tap of Connect.
17. THE Session_Controller SHALL keep the Secret, Master_Key, Check_Key, Events_Key and Host_Token out of the Status_Snapshot, logs and persisted storage during room creation and key derivation.

### Requirement 5: Session Status on the Phone

**User Story:** As the phone owner, I want to see the code, who is connected and how long is left, so that I can pair the laptop and notice an unexpected viewer.

#### Acceptance Criteria

1. WHILE the Session is Live or Reconnecting, THE Flutter_UI SHALL display the Display_Code as 4 characters, a hyphen and 4 characters (`XXXX-XXXX`), formed from the 8-character Code in its original order, and the viewer URL containing the Code, both taken from the latest Status_Snapshot.
2. WHILE the Session is Live or Reconnecting, THE Flutter_UI SHALL display the viewer count as an integer from 0 to 3 and the phone connection state as "Connected" when the Session is Live or "Reconnecting" when the Session is Reconnecting, matching the latest Status_Snapshot.
3. WHILE the Session is Live or Reconnecting and no viewer has joined since the Session started, THE Flutter_UI SHALL display a countdown in `MM:SS` form to the Status_Snapshot's pairing deadline (start of the Session plus the Pairing_Window of 10 minutes from server configuration; OQ-3), update it at least once per second, and display `00:00` (never a negative value) once the deadline has passed.
4. WHEN the first viewer joins the Session (viewer count changes from 0 to 1 or more), THE Flutter_UI SHALL stop displaying the pairing countdown and SHALL NOT display it again for the rest of the Session, even if the viewer count later returns to 0.
5. WHILE the Session is Live or Reconnecting, THE Flutter_UI SHALL display the time remaining until the Room's `expiresAt` in `HH:MM:SS` form, update it at least once per second, and display `00:00:00` (never a negative value) once `expiresAt` has passed.
6. WHEN the Session enters Ended, THE Flutter_UI SHALL display one plain-language sentence for the end reason, with a distinct sentence for each end reason value and no internal identifier shown, and a "Start new session" button. Tapping the button opens the Connect screen with an empty secret field.
7. WHEN the Flutter_UI subscribes to `nm/status`, THE Mirror_Plugin SHALL emit the current Status_Snapshot within 1 second. If no Session exists, the snapshot contains the current state with viewer count 0 and Dropped_Count 0.
8. WHEN the Session state, viewer count, phone connection state, reconnect attempt or Dropped_Count changes, THE Mirror_Plugin SHALL emit, within 1 second of the change, exactly one new Status_Snapshot that reflects all of these values after the change.
9. WHILE the Flutter_UI is closed, THE Session_Service SHALL keep the Session in its current state (Live or Reconnecting), keep forwarding allowed notifications to the Relay, and keep the Code, viewer count and expiry unchanged except for changes reported by the Relay.
10. WHEN the Flutter_UI is reopened during a running Session, THE Flutter_UI SHALL display the same Display_Code, viewer count, phone connection state and countdowns as the current Status_Snapshot, with no new Session or Room created.

### Requirement 6: App Allow List and Filtering

**User Story:** As the phone owner, I want to choose which apps are mirrored, so that banking codes and private chats stay on the phone unless I opt in.

#### Acceptance Criteria

1. WHEN the user opens the app allow list screen, THE Flutter_UI SHALL list every installed app that has a launcher entry, one row per package, with one switch per row, and each switch SHALL be on if and only if that package is in the Allow_List.
2. WHEN the Mirror_App is first started after install (no Filter_Store data exists), THE Filter_Store SHALL hold an empty Allow_List and an empty Hidden_Packages set, so that every switch on the allow list screen is off, including those for banking and messaging apps.
3. WHEN the user turns an app's switch on or off, THE Filter_Store SHALL add that package name to the Allow_List or remove it, persist only package names (no notification content, keys, Codes or Secrets), and keep the change after the Mirror_App process is stopped and restarted.
4. WHEN a notification is posted or updated by a package that is not in the Allow_List, THE Event_Filter SHALL skip the notification with reason `NOT_ALLOWED`.
5. WHEN a notification is posted or updated by the Mirror_App's own package, THE Event_Filter SHALL skip the notification with reason `OWN`, even if the Mirror_App's package is in the Allow_List.
6. WHEN a notification flagged as ongoing is posted or updated, THE Event_Filter SHALL skip the notification with reason `ONGOING`, even if its package is in the Allow_List.
7. WHEN a notification flagged as a foreground-service notification is posted or updated, THE Event_Filter SHALL skip the notification with reason `FOREGROUND_SERVICE`, even if its package is in the Allow_List.
8. WHEN a notification flagged as a group summary is posted or updated, THE Event_Filter SHALL skip the notification with reason `GROUP_SUMMARY`, even if its package is in the Allow_List.
9. IF a posted or updated notification passes criteria 4 to 8 and its package is in Hidden_Packages, THEN THE Event_Filter SHALL send a Plain_Event for it with `hidden` set to true and `title` and `text` set to the empty string, while `kind`, `id`, `pkg`, `app` and `ts` are filled as for a non-hidden event.
10. WHEN the user changes the Allow_List during a Session, THE Event_Filter SHALL apply the changed Allow_List to the first notification callback that starts after the Filter_Store change is persisted, without ending or restarting the Session and without clearing Sent_Keys.
11. WHEN a posted or updated notification matches more than one skip rule, THE Event_Filter SHALL report the first matching reason in this order: `OWN`, `ONGOING`, `FOREGROUND_SERVICE`, `GROUP_SUMMARY`, `NOT_ALLOWED`.
12. WHEN the Event_Filter skips a notification, THE Mirror_App SHALL send no event to the Relay for it, SHALL leave Sent_Keys unchanged, and SHALL leave Dropped_Count unchanged.
13. IF the Filter_Store fails to persist a switch change, THEN THE Flutter_UI SHALL return the switch to its previous position and show an error message indicating the change was not saved, and THE Filter_Store SHALL keep the Allow_List it held before the change.

### Requirement 7: Notification Parsing and Hidden Content

**User Story:** As the laptop viewer, I want each mirrored notification to show the most useful title and text, and to see that a notification arrived even when its content is hidden, so that I do not miss anything.

#### Acceptance Criteria

1. WHEN the Notification_Parser parses a Raw_Notification, THE Notification_Parser SHALL set the title to the first non-blank value, after removing leading and trailing whitespace, of these candidates in this order: conversation title, title, big title, last messaging-style message sender. If no candidate is non-blank, the title SHALL be `""`. A value is blank when it is null, or empty after removing leading and trailing whitespace.
2. WHEN the Notification_Parser parses a Raw_Notification, THE Notification_Parser SHALL set the text to the first non-blank trimmed value of these candidates in this order: the last messaging-style message text, big text, text, inbox lines, sub text. If no candidate is non-blank, the text SHALL be `""`.
3. WHEN the Notification_Parser uses the last messaging-style message text as the text, and the trimmed message sender is non-blank and is not exactly equal (case-sensitive) to the chosen title, THE Notification_Parser SHALL prefix the text with `<sender>: `, where `<sender>` is the trimmed sender. Otherwise it SHALL add no prefix.
4. WHEN the Notification_Parser evaluates the inbox lines candidate, THE Notification_Parser SHALL trim each line, drop blank and null lines, and join the remaining lines in their original order with a single newline character. If no lines remain, the candidate SHALL count as blank.
5. IF a Raw_Notification has no non-blank title candidate and no non-blank text candidate, THEN THE Notification_Parser SHALL mark the content hidden and return `""` as both the title and the text.
6. IF the ranking of a Raw_Notification reports the notification as suspended, THEN THE Notification_Parser SHALL mark the content hidden and return `""` as both the title and the text, even when non-blank candidates exist. If the suspended flag is unavailable (null, for example below API 28), THE Notification_Parser SHALL treat the notification as not suspended.
7. WHEN the Event_Filter builds a posted or updated Plain_Event for a package in the Allow_List, and the parsed content is hidden or the package is in Hidden_Packages, THE Event_Filter SHALL send the Plain_Event with `hidden` set to true and `title` and `text` set to `""`, and SHALL NOT drop the event.
8. WHEN the Event_Filter builds a posted or updated Plain_Event whose content is not hidden, THE Event_Filter SHALL set `hidden` to false and truncate the title to at most 200 code points and the text to at most 2,000 code points. Truncation SHALL never split a surrogate pair. If the serialized plaintext JSON would still be larger than 8,192 UTF-8 bytes, THE Event_Filter SHALL shorten the text first and then the title until it fits, and SHALL leave `id`, `pkg`, `kind`, `ts` and `hidden` unchanged.
9. WHEN the Event_Filter builds a removed Plain_Event, THE Event_Filter SHALL set `hidden` to false and `title` and `text` to `""`.
10. THE Notification_Parser SHALL return a result with non-null title and text strings and a hidden flag for every Raw_Notification, including one where all optional fields are null and one where all string fields are blank, and SHALL NOT throw an exception.
11. WHILE no Session is Live or Reconnecting, THE Listener_Service SHALL return from notification posted and removed callbacks without reading notification content and without passing anything to the Notification_Parser or Event_Filter.

### Requirement 8: Plaintext Event Construction

**User Story:** As the laptop viewer, I want every event to fit the protocol's size limit and field rules, so that the browser can always decrypt and display it.

#### Acceptance Criteria

1. THE Event_Filter SHALL build each Plain_Event with exactly the 8 fields of protocol §2.5 (`kind`, `id`, `pkg`, `app`, `title`, `text`, `ts`, `hidden`). It SHALL set `kind` to one of `posted`, `updated` or `removed`, and SHALL use `""` instead of null or an omitted field for every string field, including `app` when the app label is unavailable.
2. THE Event_Filter SHALL set `id` to the Android notification key, unmodified and untruncated, so that the posted, updated and removed events for one notification carry the same `id`. It SHALL set `pkg` to the Android package name, unmodified and untruncated. It SHALL set `ts` to the device clock time at which the Event_Filter builds the Plain_Event, as an integer in Unix epoch milliseconds.
3. WHEN the Event_Filter builds a Plain_Event, THE Event_Filter SHALL keep only the first 200 code points of `title`, the first 2,000 code points of `text` and the first 100 code points of `app`, and SHALL leave unchanged any string at or under its limit. It SHALL apply these limits before the size check in criterion 4.
4. IF the Plain_Event serialised to JSON, before padding, exceeds 8192 UTF-8 bytes, THEN THE Event_Filter SHALL repeatedly replace `text` with its first floor(n/2) code points, where n is the current code-point count of `text`. Only when `text` is `""` SHALL it do the same to `title`. It SHALL stop as soon as the serialised Plain_Event is at most 8192 bytes, and SHALL leave `kind`, `id`, `pkg`, `app`, `ts` and `hidden` unchanged.
5. THE Event_Filter SHALL truncate strings only at code-point boundaries, so that no surrogate pair is split and every truncated string is valid UTF-16 that encodes to valid UTF-8.
6. IF the serialised Plain_Event, before padding, still exceeds 8192 UTF-8 bytes when `title` and `text` are both `""`, THEN THE Session_Controller SHALL drop the event without sending it to the Relay and SHALL increment the Dropped_Count by exactly 1.
7. WHEN the Event_Filter builds a Plain_Event of kind `posted` or `updated`, and the Notification_Parser marked the content as hidden or `pkg` is in Hidden_Packages, THE Event_Filter SHALL set `hidden` to true and set `title` and `text` to `""`. Otherwise, for `posted` and `updated` events, it SHALL set `hidden` to false.
8. WHEN the Event_Filter builds a Plain_Event of kind `removed`, THE Event_Filter SHALL set `title` and `text` to `""` and `hidden` to false, whatever the Notification_Parser result or Hidden_Packages membership.
9. FOR ALL Plain_Event values, serialising to JSON and then parsing SHALL produce a Plain_Event equal in all 8 fields (round-trip property). This SHALL hold for string fields containing U+0000 to U+001F control characters, `"` and `\`, non-BMP code points (surrogate pairs), and strings at the maximum lengths of criterion 3.
10. IF the Session_Controller drops an event under criterion 6, THEN THE Session_Controller SHALL leave Last_Seq unchanged, send no Envelope for that event, keep the Session in its current state, and process the next notification normally.

### Requirement 9: Event Encryption and Sequence

**User Story:** As the laptop viewer, I want each event encrypted exactly as the protocol defines, so that my browser can decrypt it and detect missing or replayed events.

#### Acceptance Criteria

1. WHEN the Event_Encryptor encrypts a Plain_Event, THE Event_Encryptor SHALL assign `seq` equal to Last_Seq + 1 (so the first Envelope of a Session has `seq` 1) and, only after encryption succeeds, set Last_Seq to that `seq`, so that within one Session no two Envelopes share a `seq` and successive successful Envelopes have `seq` values increasing by exactly 1.
2. WHEN the Event_Encryptor encrypts a Plain_Event, THE Event_Encryptor SHALL build a 12-byte nonce consisting of the 4-byte Nonce_Prefix of the current Session followed by the 8-byte big-endian unsigned encoding of `seq`.
3. WHEN the Event_Encryptor encrypts a Plain_Event, THE Event_Encryptor SHALL encrypt with AES-256-GCM under the Events_Key, using as AAD the exact UTF-8 bytes of `nm1|<Code>|<seq>`, where `<Code>` is the 8-character Code without hyphen and `<seq>` is the decimal ASCII value of `seq` with no leading zeros.
4. WHEN the Event_Encryptor encrypts a Plain_Event whose serialised UTF-8 JSON is at most 8192 bytes, THE Event_Encryptor SHALL append ASCII space bytes (0x20) until the byte length equals the smallest bucket in [256, 512, 1024, 2048, 4096, 8192] that is greater than or equal to the serialised length, appending zero bytes when the serialised length already equals a bucket size.
5. WHEN the Event_Encryptor encrypts a Plain_Event, THE Event_Encryptor SHALL produce an Envelope with `v` equal to 1, `seq` equal to the assigned sequence number, `nonce` equal to the base64url-without-padding encoding of the 12-byte nonce, and `ct` equal to the base64url-without-padding encoding of the ciphertext followed by the 16-byte authentication tag (decoded length equal to padded plaintext length + 16).
6. IF encryption throws an exception, THEN THE Event_Encryptor SHALL return no Envelope and leave Last_Seq unchanged, and THE Session_Controller SHALL increment the Dropped_Count by 1, emit an updated Status_Snapshot that contains no notification content, and keep the Session in its current state.
7. IF the next `seq` (Last_Seq + 1) would exceed 2^53 − 1, THEN THE Event_Encryptor SHALL throw an exception without producing an Envelope and without changing Last_Seq, so that the handling in criterion 6 applies.
8. THE Event_Encryptor SHALL produce Envelopes such that, for every Plain_Event, Code and Secret (including non-ASCII Secrets), decrypting the Envelope with the Node reference (`server/tools/demo-crypto.mjs`) using the same Code, Secret and Salt, then removing trailing 0x20 bytes, yields JSON equal to the Plain_Event in all 8 fields (round-trip property).
9. THE Native_Layer SHALL pass JVM unit tests that reproduce every value in `shared/crypto-vectors.json` byte-for-byte, where any single differing value fails the test.
10. THE Native_Layer SHALL pass an instrumented test on an Android emulator or device that reproduces every value in `shared/crypto-vectors.json` byte-for-byte, including the non-ASCII Secret vectors, where any single differing value fails the test.
11. THE Mirror_App SHALL compile `CryptoEngine.kt` from the `shared/kotlin` source, with no second copy of `CryptoEngine.kt` in the Mirror_App source tree, so that one implementation exists.
12. IF the serialised UTF-8 JSON of a Plain_Event exceeds 8192 bytes, THEN THE Event_Encryptor SHALL throw an exception without producing an Envelope and without changing Last_Seq, so that the event is not sent and the handling in criterion 6 applies.
13. IF the Event_Encryptor is asked to encrypt a Plain_Event after it has been destroyed at Session end, THEN THE Event_Encryptor SHALL throw an exception without producing an Envelope.

### Requirement 10: Event Kinds

**User Story:** As the laptop viewer, I want to see when a notification is new, changed or dismissed, so that the feed matches the phone.

#### Acceptance Criteria

1. WHEN Android posts a notification that passes every Event_Filter skip check (not own package, not ongoing, not a foreground service, not a group summary, package in the Allow_List) and whose key is not in Sent_Keys, THE Event_Filter SHALL produce a Plain_Event with `kind` `posted` and add the key to Sent_Keys as the most recently used key.
2. WHEN Android posts a notification that passes every Event_Filter skip check and whose key is already in Sent_Keys, THE Event_Filter SHALL produce a Plain_Event with `kind` `updated` and mark the key as the most recently used key in Sent_Keys.
3. IF a posted notification is skipped by any Event_Filter skip check, THEN THE Event_Filter SHALL produce no Plain_Event and leave Sent_Keys unchanged.
4. WHEN Android removes a notification whose key is in Sent_Keys, THE Event_Filter SHALL produce a Plain_Event with `kind` `removed` for that key and remove the key from Sent_Keys, whether or not the package is still in the Allow_List.
5. IF Android removes a notification whose key is not in Sent_Keys, THEN THE Event_Filter SHALL produce no Plain_Event, leave Sent_Keys unchanged, and return a skip with reason `NOT_SENT_BEFORE`.
6. THE Sent_Keys SHALL hold at most 1,000 keys. WHEN a key is added while Sent_Keys holds 1,000 keys, THE Sent_Keys SHALL evict the least recently used key, where a key's use is its most recent `posted` or `updated` event.
7. IF a key evicted from Sent_Keys is posted again in the same Session, THEN THE Event_Filter SHALL treat it as a new key and set `kind` to `posted`. If an evicted key is removed instead, criterion 5 applies.
8. WHEN a new Session starts, THE Sent_Keys SHALL be empty, so the first event for any key in that Session has `kind` `posted`.

### Requirement 11: Sending and Outbound Queue

**User Story:** As the laptop viewer, I want events delivered in order and short network drops not to lose them, so that my feed is complete and trustworthy.

#### Acceptance Criteria

1. WHILE the Session is Live and the Outbound_Queue is empty, WHEN a Plain_Event is submitted, THE Session_Controller SHALL encrypt the Plain_Event exactly once, with `seq` equal to Last_Seq + 1, and pass the resulting `event` frame to the Mirror_Socket.
2. WHILE the Session is Reconnecting, WHEN a Plain_Event is submitted, THE Session_Controller SHALL encrypt the Plain_Event exactly once and append the resulting `event` frame to the tail of the Outbound_Queue without passing it to the Mirror_Socket.
3. IF the Mirror_Socket reports that it did not accept a frame while the Session is Live, or a Plain_Event is submitted while the Session is Live and the Outbound_Queue is not empty, THEN THE Session_Controller SHALL append the already-encrypted frame to the tail of the Outbound_Queue, keeping its `seq`, `nonce` and `ct` unchanged.
4. IF appending a frame makes the Outbound_Queue hold more than 50 frames, THEN THE Session_Controller SHALL remove frames from the head (lowest `seq`) until the Outbound_Queue holds exactly 50 frames and increment the Dropped_Count by 1 for each removed frame.
5. WHEN a `ready` message is received, THE Session_Controller SHALL pass the queued frames to the Mirror_Socket one at a time in increasing `seq` order, removing each frame from the Outbound_Queue only after the Mirror_Socket accepts it, and SHALL send each frame with the same `seq`, `nonce` and `ct` it had when queued (no re-encryption).
6. IF the Mirror_Socket does not accept a frame during the flush of criterion 5, THEN THE Session_Controller SHALL stop the flush, keep that frame and all later frames in the Outbound_Queue in their original `seq` order, and leave the Dropped_Count unchanged.
7. THE Session_Controller SHALL pass `event` frames to the Mirror_Socket in strictly increasing `seq` order across the whole Session, including frames sent directly, frames sent from the Outbound_Queue, and frames sent after any number of reconnects.
8. WHILE the Session is in a state other than Live or Reconnecting, WHEN a Plain_Event is submitted, THE Session_Controller SHALL discard the Plain_Event without encrypting it, leaving Last_Seq, the Outbound_Queue and the Dropped_Count unchanged.
9. THE Session_Controller SHALL run all Session state changes, encryptions, Outbound_Queue changes and frame sends on one serial executor, so that no two of these operations run concurrently.
10. IF the Relay sends an `error` message with code `rate_limited`, THEN THE Session_Controller SHALL increment the Dropped_Count by exactly 1 per such message, keep the Session in its current state, keep the Mirror_Socket open, and not resend the rejected frame.

### Requirement 12: Reconnect

**User Story:** As the phone owner, I want the phone to reconnect on its own after a short network drop, so that I do not have to pair again.

#### Acceptance Criteria

1. WHILE the Session is Connecting, Live or Reconnecting, WHEN the Mirror_Socket reports a transport failure or a close that was not preceded by a server `closed` message or a session-ending server `error` (Requirement 13), THE Session_Controller SHALL set the Session state to Reconnecting and, only if no Grace_Deadline is currently set, set the Grace_Deadline to exactly 110 seconds after that failure, so that further failures within the same outage do not move the Grace_Deadline.
2. WHILE the Session is Reconnecting, THE Session_Controller SHALL schedule each reconnect attempt n (n = 1 for the first attempt of an outage, increased by 1 for each later scheduled attempt, including after each attempt that fails before `ready`) after a delay drawn uniformly from [0, min(30 000 ms, 1 000 ms × 2^(n−1))] and capped at the time remaining until the Grace_Deadline, so that no attempt is scheduled after the Grace_Deadline.
3. WHILE the Session is Reconnecting, WHEN Android reports an available network, THE Session_Controller SHALL cancel any pending scheduled reconnect attempt and open the Mirror_Socket without waiting for the remaining backoff delay, leaving the Grace_Deadline unchanged.
4. WHEN a reconnect attempt opens the Mirror_Socket, THE Mirror_Socket SHALL send `hello` with role `host` and the same Code and Host_Token that the Session received from `POST /api/rooms`, and THE Session_Controller SHALL NOT send `POST /api/rooms` while the Session is Reconnecting.
5. WHEN `ready` is received after a reconnect, THE Session_Controller SHALL set the Session state to Live with the same Code, Host_Token, Events_Key and Nonce_Prefix, give the next encrypted event `seq` equal to Last_Seq + 1, reset the reconnect attempt counter to 0 and clear the Grace_Deadline.
6. IF the Grace_Deadline is reached while the Session is Reconnecting and no `ready` has been received, THEN THE Session_Controller SHALL cancel any pending reconnect attempt, close any open Mirror_Socket and end the Session with reason `PhoneOfflineTooLong` no later than 110 seconds after the failure that set the Grace_Deadline.
7. WHEN a Session ends, THE Session_Controller SHALL stay in Ended, make no further reconnect attempt, open no Mirror_Socket and create no Room until the user starts a new Session.
8. WHILE the Session is Reconnecting, THE Session_Controller SHALL emit a Status_Snapshot with state Reconnecting and the current reconnect attempt number n each time n changes.

### Requirement 13: Server Message Handling

**User Story:** As the phone owner, I want the phone to react correctly to the relay's messages, so that the session ends cleanly when the relay ends it.

#### Acceptance Criteria

1. WHEN a `ready` message with role `host` is received on the Mirror_Socket of the current Session, THE Session_Controller SHALL enter Live (from Connecting or Reconnecting), set the viewer count to the message's `viewers` value (integer 0 to 3), send every frame in the Outbound_Queue in ascending `seq` order, and emit a Status_Snapshot showing Live and that viewer count.
2. WHEN a `presence` message is received, THE Session_Controller SHALL set the viewer count to the message's `viewers` value and emit a Status_Snapshot with that count, and THE Session_Service SHALL update the foreground notification to show that count within 1 second of receipt.
3. WHEN a `ping` message is received, THE Mirror_Socket SHALL send exactly one `pong` message on the same socket within 1 second, and THE Session_Controller SHALL leave the Session state, viewer count and Last_Seq unchanged.
4. WHEN a `closed` message is received, THE Session_Controller SHALL end the Session with the mapped reason (`expired` → `ServerExpired`, `disconnected` → `ServerDisconnected`, `idle` → `ServerIdle`, `limit` → `ServerLimit`, `shutdown` → `ServerShutdown`), treat the following socket close as part of that end instead of as a transport failure, and make no further connection attempt for that Session.
5. IF an `error` message with code `invalid_code` is received, THEN THE Session_Controller SHALL end the Session with reason `InvalidCode` and make no further connection attempt for that Session.
6. IF an `error` message with code `unauthorized` is received, THEN THE Session_Controller SHALL end the Session with reason `Unauthorized` and make no further connection attempt for that Session.
7. IF an `error` message with code `replaced` is received, THEN THE Session_Controller SHALL end the Session with reason `Replaced` and make no further connection attempt for that Session.
8. IF an `error` message with code `bad_message`, `unknown_type`, `frame_too_large`, `not_hello` or `invalid_role` is received, THEN THE Session_Controller SHALL end the Session with reason `InternalError` and make no further connection attempt for that Session.
9. WHEN a message with a `type` other than `ready`, `presence`, `ping`, `pong`, `event`, `closed` or `error` is received, or a `pong` message is received, THE Session_Controller SHALL ignore the message and leave the Session state, viewer count, Outbound_Queue and Dropped_Count unchanged.
10. IF a `closed` message has a `reason` not listed in criterion 4, THEN THE Session_Controller SHALL end the Session with reason `ServerDisconnected` and make no further connection attempt for that Session.
11. IF an `error` message has a code that is not `rate_limited` and is not listed in criteria 5 to 8, or a received text frame is not valid JSON or has no string `type` field, THEN THE Session_Controller SHALL ignore the frame and keep the Session in its current state.
12. WHILE the Session is Ended, WHEN any message arrives from the Relay on that Session's Mirror_Socket, THE Session_Controller SHALL ignore it and SHALL NOT change the end reason already recorded.
13. THE `shared/protocol.md` §4 known error code list SHALL include `replaced`, which the Relay already sends (documentation fix, no wire change).

### Requirement 14: Session Keep-Alive

**User Story:** As the laptop viewer, I want the session to stay open during a quiet hour, so that I still get notifications that arrive later.

(Default for OQ-2.)

#### Acceptance Criteria

1. WHILE the Session is Live, THE Session_Controller SHALL send a JSON `{"type":"ping"}` message on the Mirror_Socket 60 seconds (±2 seconds) after entering Live and every 60 seconds (±2 seconds) after that, whether or not events were sent in between.
2. WHEN the Session leaves Live (to Reconnecting or Ended), THE Session_Controller SHALL stop sending JSON pings, and WHEN the Session re-enters Live, THE Session_Controller SHALL restart the 60-second interval from the moment of re-entry.
3. THE Session_Controller SHALL send JSON pings outside the Outbound_Queue, SHALL NOT assign them a `seq` or change Last_Seq, SHALL NOT count them in Dropped_Count, and SHALL ignore inbound `pong` messages without changing the Session state or the Status_Snapshot.
4. IF a JSON ping cannot be written to the Mirror_Socket, THEN THE Session_Controller SHALL discard that ping without queuing or retrying it and SHALL leave the Session state unchanged until the Mirror_Socket reports a transport failure.
5. WHILE the Mirror_Socket is open, THE Mirror_Socket SHALL send WebSocket transport pings every 25 seconds (±2 seconds).
6. IF no WebSocket transport pong is received within 25 seconds of a transport ping, THEN THE Mirror_Socket SHALL close the connection and report a transport failure, and THE Session_Controller SHALL enter Reconnecting with the Grace_Deadline as defined for transport failures.
7. WHILE the Session is Live with at least one viewer connected, a TTL of 8 hours, and no notification events sent for 60 continuous minutes, THE Session_Controller SHALL remain Live for the whole 60 minutes, and the Relay SHALL NOT end the Room with a `closed` message of reason `idle`.

### Requirement 15: Ending a Session

**User Story:** As the phone owner, I want to stop mirroring with one tap, so that the browser stops receiving notifications immediately.

#### Acceptance Criteria

1. WHEN the user taps Disconnect in the Flutter_UI or in the foreground notification while the Session state is Connecting, Live or Reconnecting, THE Room_Client SHALL send exactly one `DELETE /api/rooms/<Code>` request for the Session's Code with header `Authorization: Bearer <Host_Token>`.
2. WHEN the `DELETE` request returns 204 or 404, THE Session_Controller SHALL end the Session with reason `UserStopped`.
3. IF the `DELETE` request fails with a network error, returns any status other than 204 or 404, or gets no response within 10 seconds of being sent, THEN THE Session_Controller SHALL end the Session with reason `UserStopped`, wipe local state as defined in criterion 4, and send no further `DELETE` request for that Code.
4. WHEN a Session ends, THE Session_Controller SHALL close the Mirror_Socket, zero-fill the Events_Key, and discard the Host_Token, the Outbound_Queue and the Sent_Keys, so that afterwards none of these is referenced by the Session_Controller and notifications submitted to it are ignored without sending any frame.
5. WHEN a Session ends, THE Session_Service SHALL remove the foreground notification and stop itself within 2 seconds of the Session reaching the Ended state.
6. WHEN the user taps Disconnect, THE Session_Controller SHALL send no event frame to the Mirror_Socket from the moment of the tap until the Session has ended, and SHALL discard any Plain_Event submitted in that interval.
7. IF the user taps Disconnect again while a `DELETE` request for the Session is pending or after the Session has ended, THEN THE Session_Controller SHALL send no additional `DELETE` request and leave the Session state and end reason unchanged.
8. WHEN a Session ends with reason `UserStopped`, THE Session_Controller SHALL emit a Status_Snapshot with state `ended` and end reason `UserStopped`, and THE Flutter_UI SHALL show the Ended screen with the reason in plain words and a "Start new session" action.

### Requirement 16: Foreground Service and Process Lifecycle

**User Story:** As the phone owner, I want mirroring to keep running while the screen is off and to show clearly that it is on, so that I can rely on it and always know it is active.

#### Acceptance Criteria

1. WHEN the Mirror_Plugin starts the Session_Service for a new Session, THE Session_Service SHALL call `startForeground` with the foreground service type declared under criterion 9 and a notification reading "Mirroring · Connecting", before the Session_Controller begins key derivation and within 5 seconds of the `startForegroundService` call.
2. WHILE the Session is Deriving or CreatingRoom, THE Session_Service SHALL show the text "Mirroring · Connecting" and a Disconnect action in the foreground notification.
3. WHILE the Session is Connecting, Live or Reconnecting, THE Session_Service SHALL show the Display_Code in `XXXX-XXXX` form, the current viewer count as an integer, and a Disconnect action in the foreground notification.
4. WHEN the Session_Controller records a new viewer count from a `ready` or `presence` message, THE Session_Service SHALL update the foreground notification to show that count within 1 second, without posting a second notification.
5. THE Session_Service SHALL return `START_NOT_STICKY` from every `onStartCommand` call, so that Android does not recreate the Session_Service after the process is killed.
6. WHEN the Mirror_App starts after its process was killed while a Session was in any state other than Idle or Ended, THE Flutter_UI SHALL show the Idle state with no Display_Code from the killed Session, and THE Mirror_App SHALL make no request to the Relay for the killed Session's Room until the user starts a new Session.
7. WHEN the Mirror_Plugin starts the Session_Service, THE Mirror_Plugin SHALL hand the Secret to the Session_Service in memory only, and the start Intent SHALL contain no extra holding the Secret or any value derived from the Secret.
8. WHEN Android calls `Service.onTimeout` (API 35+) during a Session, THE Session_Service SHALL end the Session with reason `FgsTimeout` and call `stopSelf` before `onTimeout` returns.
9. THE Session_Service SHALL declare a foreground service type chosen from current official Android documentation that permits a 24-hour Session (OQ-4; leading candidate `specialUse`). **[S24]**
10. WHEN the Session_Service is destroyed while the Session is in any state other than Idle or Ended, THE Session_Controller SHALL end the Session with reason `ServiceDestroyed` and wipe the keys, Host_Token and Outbound_Queue, without sending `DELETE /api/rooms/<Code>`.
11. WHEN a Session enters Ended for any reason, THE Session_Service SHALL remove the foreground notification and stop itself within 2 seconds. THE Flutter_UI SHALL then show the end reason as described in Requirement 5 criterion 6.
12. WHEN a Session started with `ttlSeconds` 86400 runs on the S24 with the screen off and at least one viewer connected, THE Session_Service SHALL stay in the foreground, with no `Service.onTimeout` call and the Session Live, until the Room's `expiresAt`. **[S24]**

### Requirement 17: Secrecy of Secrets and Content on the Phone

**User Story:** As the phone owner, I want my secret, keys and notification content to stay out of logs, storage and status, so that nothing leaks from the phone itself.

#### Acceptance Criteria

1. THE Mirror_Plugin SHALL emit Status_Snapshots that contain none of the following, in any encoding (raw, hex or Base64): the Secret, the Master_Key, the Check_Key, the Events_Key, the Host_Token, or the `id`, `pkg`, `app`, `title` or `text` value of any Raw_Notification or Plain_Event.
2. THE Filter_Store SHALL persist only the package names in the Allow_List and Hidden_Packages, and SHALL persist no notification content, Secret, key, Host_Token or Code.
3. THE Mirror_App SHALL keep the Secret, the Master_Key, the Check_Key, the Events_Key, the Host_Token, the Outbound_Queue and the Sent_Keys in process memory only, and SHALL NOT write them to SharedPreferences, files, databases or `Intent` extras.
4. THE Mirror_App SHALL write to logcat, in both debug and release builds, no notification content (`title`, `text`, `pkg`, `app` or notification key), no Secret, no key in any encoding, no Host_Token, and no more than the first 2 characters of the Code.
5. IF a component of the Mirror_App logs an exception that occurred while handling a notification, the Secret, a key or the Host_Token, THEN THE Mirror_App SHALL log only the exception class name, without its message or stack-trace arguments.
6. THE Mirror_App SHALL declare `allowBackup="false"` in its manifest.
7. THE Mirror_App SHALL declare data extraction rules that exclude all app data domains from both cloud backup and device-to-device transfer.
8. THE Room_Client and THE Mirror_Socket SHALL send neither the Secret nor the Master_Key, the Check_Key or the Events_Key to any server, and SHALL send only the `kdf`, Salt and Check_Value fields defined by the protocol for key verification.
9. WHEN the Session enters Ended for any end reason, THE Session_Controller SHALL zero-fill the Events_Key and Check_Key byte arrays, drop its reference to the Host_Token, and clear the Outbound_Queue and the Sent_Keys before it emits the Ended Status_Snapshot.

### Requirement 18: Transport Security

**User Story:** As the phone owner, I want the phone to talk to the relay only over encrypted connections, so that nobody on the network can tamper with the session.

#### Acceptance Criteria

1. IF the Room_Client is constructed in a release or debug build of the Mirror_App with a base URL whose scheme is not `https` (including `http`, `ws`, `wss`, a missing scheme, an empty string or an unparseable URL), THEN THE Room_Client SHALL fail construction with an error indicating an insecure or invalid relay URL, and SHALL send no network request.
2. IF the Mirror_Socket is constructed in a release or debug build of the Mirror_App with a URL whose scheme is not `wss` (including `ws`, `http`, `https`, a missing scheme, an empty string or an unparseable URL), THEN THE Mirror_Socket SHALL fail construction with an error indicating an insecure or invalid socket URL, and SHALL open no connection.
3. IF construction of the Room_Client or the Mirror_Socket fails because of a rejected URL, THEN THE Session_Controller SHALL not create a Room, SHALL keep no Session open, and SHALL report a failed session start in the Status_Snapshot.
4. THE Mirror_App SHALL declare `usesCleartextTraffic="false"` in its manifest in both release and debug builds.
5. THE Mirror_App SHALL use a network security config that permits no cleartext traffic for any domain, in both release and debug builds.
6. THE Mirror_App SHALL use a relay base URL fixed at build time, and THE Flutter_UI SHALL offer no control for entering or changing the relay URL.
7. WHERE the Room_Client or the Mirror_Socket runs in the JVM integration test harness outside the Mirror_App, THE Room_Client and THE Mirror_Socket SHALL accept `http://` and `ws://` URLs whose host is the loopback address `127.0.0.1`.

### Requirement 19: Listener Robustness

**User Story:** As the phone owner, I want one odd notification or a listener hiccup not to break mirroring, so that the session keeps working.

#### Acceptance Criteria

1. IF a Listener_Service callback for a posted or removed notification throws an exception, THEN THE Listener_Service SHALL catch the exception inside that callback, send no event for that notification, and leave the Session in the state it had before the callback.
2. IF a Listener_Service callback throws an exception, THEN THE Listener_Service SHALL report the exception class name in the Status_Snapshot and SHALL NOT include the exception message, the stack trace, or any package name, title or text from the notification.
3. WHEN Android delivers the next posted or removed notification after a callback threw an exception, THE Listener_Service SHALL process that notification the same way it would if no exception had occurred.
4. WHEN Android disconnects the Listener_Service while a Session is Live or Reconnecting, THE Listener_Service SHALL show "Notification access lost" in the Status_Snapshot, call `requestRebind` for its own component once per disconnect, and leave the Session running and not Ended.
5. WHEN the Listener_Service reconnects while a Session is Live or Reconnecting, THE Listener_Service SHALL remove the "Notification access lost" warning from the Status_Snapshot and forward every notification posted or removed after the reconnect to the Session_Controller.
6. WHEN Android delivers a posted or removed notification, THE Listener_Service SHALL process that delivery exactly once and pass at most one Raw_Notification for it to the Session_Controller. **[S24]**
7. WHILE no Session is Live or Reconnecting, THE Listener_Service SHALL NOT parse posted or removed notifications and SHALL NOT forward them to the Session_Controller.

### Requirement 20: Build, Test and CI

**User Story:** As the developer, I want automated tests and CI jobs for the app, so that regressions in crypto, filtering and session handling are caught before release.

#### Acceptance Criteria

1. THE Mirror_App SHALL build its debug variant without errors with `minSdk` 26, `compileSdk` 37 and `targetSdk` 37.
2. WHEN a commit is pushed or a pull request is opened or updated, THE CI pipeline SHALL run Flutter analyze, Flutter test, Android `assembleDebug lintDebug testDebugUnitTest`, the JVM integration test and the existing capture-test build and lint. It SHALL also keep running the CI jobs that existed before this requirement: Node crypto vectors and server tests, browser WebCrypto vectors, Kotlin/JVM vectors and the web E2E test.
3. WHEN the JVM integration test runs, THE JVM integration test SHALL start the Relay on loopback (127.0.0.1), drive the Session_Controller against it and decrypt events with `server/tools/fake-viewer.mjs`. It SHALL pass only if every one of these checks holds: (a) pairing: the Session_Controller reaches state Live, and `fake-viewer.mjs` pairs using the Code and Secret; (b) live events: each submitted Plain_Event decrypts in the viewer to JSON equal to the submitted Plain_Event, and the Envelope `seq` values start at 1 and increase by exactly 1 per event; (c) reconnect within grace: after the test closes the host socket, the Session_Controller returns to Live with the same Code before the 110 s Grace_Deadline, and the next event's `seq` equals Last_Seq + 1; (d) stop: the Relay receives a `DELETE` for the Code, and the Session_Controller reaches Ended; (e) Relay restart: after the Relay is stopped and restarted, the Session_Controller reaches Ended within 110 s and does not create a new Room. The whole test SHALL finish within 5 minutes or count as failed.
4. THE property-based tests SHALL run at least 100 generated cases for each property that the design marks as a property test (Properties 2, 4, 5, 6, 7, 8, 9, 11, 12 and 14).
5. WHEN the instrumented test runs on an emulator at API 37 and on one emulator at an API level from 26 to 36, THE instrumented test SHALL pass only if every one of these checks holds: (a) every case in the shared crypto vectors passes on Android's crypto providers, including the non-ASCII Secret cases; (b) the Listener_Service receives, within 10 s, a notification posted by a helper test app, with the package name and notification key the helper app used; (c) the Session_Service starts as a foreground service whose foreground service type equals the type chosen for OQ-4.
6. IF any step listed in criterion 2 exits with a non-zero status or reports a lint or analyze error, THEN THE CI pipeline SHALL mark the run as failed.
7. IF a property-based test finds a failing case, THEN THE property-based test SHALL fail and report the random seed and the shrunk failing input, so the same case can be re-run.
8. IF the Relay does not accept connections on loopback within 30 s of the JVM integration test starting it, THEN THE JVM integration test SHALL fail instead of being skipped.

### Requirement 21: Device Verification on the S24

**User Story:** As the phone owner, I want the app verified on my actual phone, so that I can trust it works in daily use.

#### Acceptance Criteria

1. WHILE the S24 is connected to a Wi-Fi network with internet access, a Session is Live and one Web_Client viewer is connected, WHEN an app on the Allow_List posts 20 test notifications at least 5 seconds apart, THE Web_Client SHALL display at least 19 of the 20 notifications (95th percentile) within 1 second of posting, measured against one reference clock for both devices, and THE device test report SHALL record the measured p95 and maximum latency in milliseconds. **[S24]**
2. WHILE a Session is Live and one Web_Client viewer is connected, WHEN the user dismisses a mirrored notification on the S24, THE Web_Client SHALL remove that notification from the feed or grey it out within 1 second of the dismissal, for each of 10 test dismissals. **[S24]**
3. WHILE the S24 screen is off for a continuous period of at least 1 hour, on battery power, during a Session started with a TTL of 8 hours and with one Web_Client viewer connected, THE Session_Service SHALL keep the Session out of the Ended state with the same Code, so that a notification posted by an app on the Allow_List immediately after the screen is turned back on is displayed on the same Web_Client within 1 second without new pairing. **[S24]**
4. THE device test report SHALL record the PBKDF2 key-derivation duration in milliseconds at the iteration count the Mirror_App uses, as the median and maximum of at least 3 runs, on the S24 and on one mid-range Android device whose model and Android version are recorded. **[S24]**
5. THE device test report SHALL record, separately for at least one OTP SMS notification and at least one notification from one end-to-end encrypted messaging app (package name recorded), whether the Listener_Service received the title and text as empty, masked or readable, and whether the Web_Client showed the notification as hidden, so the hidden-content rule of Requirement 7 can be revisited. **[S24]**
6. THE device test report SHALL record, for the screen-off test of criterion 3, the battery level in percent at the start and at the end, the drain in percentage points, the screen-off duration in minutes, and whether battery saver and the battery-optimisation exemption for the Mirror_App were on or off. **[S24]**
7. THE device test report SHALL record results as presence, absence, redaction or flags only, and SHALL NOT contain any real notification title, text, sender name, OTP digits, Secret or Host_Token.
8. THE device test report SHALL record the device model, Android version, API level, build fingerprint, security patch level and the Mirror_App version under test for every result. **[S24]**
9. IF any criterion of this requirement fails on the S24, THEN THE device test report SHALL mark that criterion as failed and record the observed behaviour (for example the Session end reason shown on the phone, or the measured latency), and the requirement SHALL NOT be considered verified until a later run on the S24 passes that criterion. **[S24]**
