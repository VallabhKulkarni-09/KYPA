# Android app

- `pubspec.yaml`, `lib/`, `test/`: Flutter UI (Dart). It only sends commands and renders
  status over `nm/control` / `nm/status`.
- `android/app/src/main/kotlin/com/notificationmirror/app/`: Kotlin native layer
  (foreground service, notification listener, plugin). `core/` is pure Kotlin with no
  `android.*` imports and is unit-tested on the JVM.
- `android/helper-test-app/`: test-only app that posts synthetic notifications.
- [`capture-test/`](./capture-test/README.md): Phase 2 diagnostic listener app (unchanged).

Spec: `.kiro/specs/android-mirror-app/`. Wire format: `shared/protocol.md`.

## Toolchain (pinned)

| Tool | Version |
| --- | --- |
| Flutter | 3.50.3 stable (Dart 3.14.3) |
| JDK | 21 (a full JDK with `javac`) |
| Android SDK | Platform 37.0, Build-Tools 37.0.0 |
| AGP / Gradle / Kotlin | 9.5.3 / 9.9.4 / 2.5.0 (same as capture-test and shared/kotlin) |
| OkHttp | 5.5.1 |

Deviation from the capture test: Flutter 3.50's Gradle plugin still needs the
`org.jetbrains.kotlin.android` plugin and the legacy AGP DSL, so `android/gradle.properties`
sets `android.newDsl=false` and `android.builtInKotlin=false`. The build prints a deprecation
warning about this; migrate when Flutter supports AGP built-in Kotlin.

`CryptoEngine.kt` is compiled from `shared/kotlin/src/main/kotlin` (extra source dir in
`app/build.gradle.kts`); there is no copy in this tree.

## Relay URL

Fixed at build time; there is no runtime setting. Default is a placeholder that does not
resolve. Set the real host (no scheme):

```
./gradlew assembleDebug -Pnm.relayHost=relay.example.org
```

The app uses `https://<host>` and `wss://<host>/ws` only.

## Installable APK

```
./gradlew --no-daemon --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2g \
  -Ptarget-platform=android-arm64 -Pnm.relayHost=<host> :app:assembleRelease
```

The output is `../build/app/outputs/apk/release/app-release.apk` (arm64, about 18 MB, R8
shrinking on). It is signed with the local debug key, which is enough for sideloading.
Later updates must be signed with the same key, or you must uninstall first. The memory
flags keep the build within an 8 GB machine.

## Build and test

Run from `android/android` with `ANDROID_HOME` and `JAVA_HOME` set, after
`flutter pub get` in `android/`:

```
./gradlew assembleDebug lintDebug testDebugUnitTest   # build, lint, JVM unit/property tests
./gradlew integrationTest                             # JVM host vs real relay (needs Node, npm ci --prefix server)
cd .. && flutter analyze && flutter test              # Flutter UI
./run-instrumented-low-mem.sh                         # instrumented tests on an emulator, ~8 GB RAM safe
```

Device (S24) verification is not done yet; treat every device-dependent behaviour as
"not tested on a device".
