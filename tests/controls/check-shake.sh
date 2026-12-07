#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
command -v kotlinc >/dev/null || { echo 'kotlinc is required to run the standalone shake checks.' >&2; exit 127; }
# Extract the framework-independent class so these checks need no Android SDK.
{
  echo 'package dev.logicaltea.recorder'
  echo 'import kotlin.math.sqrt'
  sed -n '/^internal class ShakeGesture/,$p' "$root/app/src/main/java/dev/logicaltea/recorder/ShakeDetector.kt"
} > "$tmp/ShakeGesture.kt"
kotlinc "$tmp/ShakeGesture.kt" "$root/tests/controls/ShakeGestureChecks.kt" -include-runtime -d "$tmp/checks.jar"
java -jar "$tmp/checks.jar"
