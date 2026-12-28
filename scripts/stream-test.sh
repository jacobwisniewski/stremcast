#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
args=(-Pandroid.testInstrumentationRunnerArguments.runs="${RUNS:-1}")
case "${1:-}" in
  --hd|--compare)
    if [[ "$1" == --compare ]]; then
      args+=(-Pandroid.testInstrumentationRunnerArguments.compare=true)
    fi
    file=src/androidTest/assets/stress.mkv
    if [[ -e "$file" ]]; then echo "File exists: $file" >&2; exit 1; fi
    work=$(mktemp -d)
    trap 'rm -f "$file" "$work/cue.srt"; rmdir "$work"' EXIT
    printf '1\n00:00:01,000 --> 00:00:03,000\nHello\n' > "$work/cue.srt"
    ffmpeg -v error -f lavfi -i testsrc2=size=1920x1080:rate=24:d=40 \
      -f lavfi -i sine=d=40 -i "$work/cue.srt" -c:v libx264 -pix_fmt yuv420p \
      -preset veryfast -g 48 -keyint_min 48 -sc_threshold 0 -b:v 16M -maxrate 16M \
      -bufsize 16M -c:a aac -c:s srt "$file"
    args+=(-Pandroid.testInstrumentationRunnerArguments.hd=true)
    ;;
  "") args+=(-Pandroid.testInstrumentationRunnerArguments.hd=false);;
  *) echo "Usage: $0 [--hd|--compare]" >&2; exit 1;;
esac
status=0
./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=local.cuecast.StreamingTest "${args[@]}" || status=$?
grep -h StreamBench build/outputs/androidTest-results/connected/debug/*/logcat*StreamingTest*
exit "$status"
