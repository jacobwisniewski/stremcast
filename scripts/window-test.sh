#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
seconds=${1:-120}
case "$seconds" in 120|1800|10800) ;; *) echo "Use 120, 1800 or 10800 seconds"; exit 1;; esac
file=src/androidTest/assets/stress.mkv
[[ ! -e "$file" ]] || exit 1
work=$(mktemp -d)
trap 'rm -f "$file" "$work/cue.srt"; rmdir "$work"' EXIT
printf '1\n00:00:01,000 --> 00:00:03,000\nHello\n\n2\n%02d:%02d:55,000 --> %02d:%02d:57,000\nLast\n' \
  "$(((seconds-5)/3600))" "$(((seconds-5)/60%60))" "$(((seconds-5)/3600))" "$(((seconds-5)/60%60))" > "$work/cue.srt"
ffmpeg -v error -stream_loop -1 -i src/androidTest/assets/stall.mkv -i "$work/cue.srt" \
  -t "$seconds" -map 0:v -map 0:a -map 1:s -c copy "$file"
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=local.cuecast.StreamingTest \
  -Pandroid.testInstrumentationRunnerArguments.hd=true -Pandroid.testInstrumentationRunnerArguments.seconds="$seconds"
grep -h StreamBench build/outputs/androidTest-results/connected/debug/*/logcat*StreamingTest*
