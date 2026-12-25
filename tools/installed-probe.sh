#!/usr/bin/env bash
# Disposable emulator only. Use the exact APK built and installed from this tree.
set -euo pipefail
cd "$(dirname "$0")/.."
out=app/build/release
apk=$out/Agent-Mailbox-1.0.0-rc.1.apk
target=$(adb shell -n pm path org.agentmailbox.app | tr -d '\r' | sed -n 's/^package://p')
test "$(adb shell -n sha256sum "$target" | cut -d' ' -f1)" = "$(sha256sum "$apk" | cut -d' ' -f1)"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -encoding UTF-8 -classpath "$out/classes" -d "$tmp" tools/InstalledProbe.java
"$out/sdk/android-37.0/d8" --lib "$out/android.jar" --classpath "$out/compiled.jar" --min-api 26 --output "$tmp/probe.jar" "$tmp"/org/agentmailbox/app/core/InstalledProbe*.class
remote=/data/local/tmp/agent-mailbox-probe-$$.jar
adb push "$tmp/probe.jar" "$remote"
trap 'adb shell -n rm -f "$remote"; rm -rf "$tmp"' EXIT
adb shell -n chmod 444 "$remote"
adb shell -n "CLASSPATH=$target:$remote app_process /system/bin org.agentmailbox.app.core.InstalledProbe $target"
