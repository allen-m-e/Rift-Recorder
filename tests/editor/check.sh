#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
main="$root/app/src/main/java/dev/logicaltea/recorder"
kotlinc "$main/ClipEdits.kt" "$main/ClipFrameTimeline.kt" \
  "$root/tests/editor/ClipEditorChecks.kt" "$root/tests/editor/FrameTimelineChecks.kt" \
  -include-runtime -d "$tmp/editor-checks.jar"
java -cp "$tmp/editor-checks.jar" dev.logicaltea.recorder.ClipEditorChecksKt
java -cp "$tmp/editor-checks.jar" dev.logicaltea.recorder.FrameTimelineChecksKt
