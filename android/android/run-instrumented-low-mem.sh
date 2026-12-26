#!/usr/bin/env bash
# Runs the instrumented tests on a machine with little RAM (about 8 GB).
# Gradle and the emulator never run at the same time:
#   1. build the APKs with a small, short-lived Gradle process,
#   2. start a 1.5 GB headless emulator,
#   3. install and run the tests with adb only, then stop the emulator.
# Usage: android/android/run-instrumented-low-mem.sh [avd-name]
set -euo pipefail

AVD="${1:-nm-capture-api37}"
export JAVA_HOME="${JAVA_HOME:-$HOME/development/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="$HOME/development/flutter/bin:$JAVA_HOME/bin:$PATH"
ADB="$ANDROID_HOME/platform-tools/adb"
cd "$(dirname "$0")"

./gradlew --stop -q || true
./gradlew --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1536m -XX:MaxMetaspaceSize=512m" \
  -Pkotlin.compiler.execution.strategy=in-process \
  :app:assembleDebug :app:assembleDebugAndroidTest :helper-test-app:assembleDebug

"$ANDROID_HOME/emulator/emulator" -avd "$AVD" -no-window -no-snapshot -no-audio \
  -no-boot-anim -gpu swiftshader_indirect -memory 1536 -cores 2 > /tmp/nm-emulator.log 2>&1 &
trap '"$ADB" emu kill >/dev/null 2>&1 || true' EXIT
"$ADB" wait-for-device
until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do sleep 5; done

OUT=../build
"$ADB" install -r -g "$OUT/helper-test-app/outputs/apk/debug/helper-test-app-debug.apk"
"$ADB" install -r -g "$OUT/app/outputs/apk/debug/app-debug.apk"
"$ADB" install -r -g "$OUT/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
"$ADB" shell am instrument -w -r com.notificationmirror.app.test/androidx.test.runner.AndroidJUnitRunner \
  | tee /tmp/nm-instrumented.txt | grep -E "^OK|FAILURES|Tests run|INSTRUMENTATION_STATUS: test="
grep -q "^OK (" /tmp/nm-instrumented.txt
