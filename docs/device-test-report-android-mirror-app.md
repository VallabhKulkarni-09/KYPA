# Device test report: android-mirror-app

**Status: not tested on a device.** Fill this in while running task 18.2
(`.kiro/specs/android-mirror-app/tasks.md`). A criterion counts as verified only after a
passing run on the S24 (Requirement 21.9).

Record only presence, absence, redaction or flags. Never write a real notification title,
text, sender name, OTP digits, secret, host token or full room code here (Requirement 21.7).

## Devices under test

Fill in one column per device (Requirement 21.8). The mid-range device is used for the
PBKDF2 row only.

| Field | S24 | Mid-range device |
| --- | --- | --- |
| Model | | |
| Android version | | |
| API level | | |
| Build fingerprint (`adb shell getprop ro.build.fingerprint`) | | |
| Security patch level (`ro.build.version.security_patch`) | | |
| Mirror app version (versionName / versionCode) | | |
| Relay host used for the run | | |
| Date of run | | |

## Results

| Req | Criterion | Pass / fail | Observed behaviour and measurements |
| --- | --- | --- | --- |
| 21.1 | 20 helper notifications 5 s apart on Wi-Fi: at least 19 shown in the browser within 1 s | | p95 = ___ ms, max = ___ ms, shown ___/20 |
| 21.2 | 10 dismissals on the phone: each removed or greyed in the browser within 1 s | | ___/10 within 1 s |
| 21.3 | Screen off for 1 h or more on battery, 8 h TTL, 1 viewer: same code afterwards and a new notification shows within 1 s | | Session state after the run: ___ |
| 21.4 | PBKDF2 at 600,000 iterations, median and max of 3 runs | | S24: median ___ ms, max ___ ms. Mid-range: median ___ ms, max ___ ms |
| 21.5 | OTP SMS: title and text arrived as empty / masked / readable; browser showed hidden yes/no | | |
| 21.5 | E2E messaging app (package: ___): title and text arrived as empty / masked / readable; browser showed hidden yes/no | | |
| 21.6 | Battery during the 21.3 run | | start ___ %, end ___ %, drain ___ points, ___ min screen off, saver on/off, battery exemption on/off |
| 16.9, 16.12 | 24 h TTL, screen off, 1 viewer: service stays foreground until `expiresAt`, no `onTimeout` (OQ-4) | | End reason shown: ___ |
| 1.7 | Restricted-settings flow for the sideloaded APK on the welcome screen matches the device | | |
| 19.6 | Each posted or removed notification is handled once (no duplicate events in the browser) | | |

## How to run

1. **Prepare the device.** Install the helper app:
   `./gradlew :helper-test-app:installDebug` from `android/android`.
   Allow it in the mirror app's allow list.
2. **Latency (21.1).** Start a session and pair one browser. Then run:
   ```
   adb shell am start -n com.notificationmirror.helpertest/.PostActivity --es mode latency
   ```
   This posts "Latency test N/20" every 5 s. The text carries `postedAtMs=<epoch ms>`.
   - Compare each value with the time the browser shows the item.
   - Use one reference clock, for example a laptop synced by NTP and
     `adb shell date +%s%3N` to measure the phone's clock offset.
3. **PBKDF2 (21.4).** Time each start from the Connect tap to the CreatingRoom state.
   - Do 3 runs per device.
   - Use `adb logcat -s NotificationMirror`. It logs events only, never content.
4. **Battery (21.6).** Read the level with `adb shell dumpsys battery` at the start and the
   end of the run.

## Failures and re-runs

| Date | Criterion | What happened | Re-run result |
| --- | --- | --- | --- |
| | | | |
