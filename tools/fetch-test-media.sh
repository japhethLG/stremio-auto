#!/bin/bash
# Downloads Media3 test media fixtures into app/src/androidTest/assets/media/.
#   tools/fetch-test-media.sh [--force]
set -euo pipefail
cd "$(dirname "$0")/.."

BASE_URL="https://raw.githubusercontent.com/androidx/media/release/libraries/test_data/src/test/assets/media"
OUT_DIR="app/src/androidTest/assets/media"
FORCE="${1:-}"

mkdir -p "$OUT_DIR"

FILES=(
  "mp4/long_1080p_lowbitrate.mp4:long_1080p_lowbitrate.mp4"
  "mp4/sample.mp4:sample.mp4"
  "mkv/sample.mkv:sample.mkv"
  "mkv/sample_with_srt.mkv:sample_with_srt.mkv"
  "mp4/sample_ac3.mp4:sample_ac3.mp4"
  "mkv/sample_with_dts.mkv:sample_with_dts.mkv"
  "mp4/sample_eac3.mp4:sample_eac3.mp4"
)

for entry in "${FILES[@]}"; do
  src="${entry%%:*}"
  dst="$OUT_DIR/${entry##*:}"
  if [ "$FORCE" != "--force" ] && [ -s "$dst" ]; then
    echo "exists: $dst ($(wc -c < "$dst" | tr -d ' ') bytes)"
    continue
  fi
  echo "fetching: $src -> $dst"
  tmp="$dst.tmp"
  curl -fsSL --retry 3 --retry-delay 2 "$BASE_URL/$src" -o "$tmp"
  [ -s "$tmp" ] || { echo "error: downloaded empty file for $src" >&2; rm -f "$tmp"; exit 1; }
  mv "$tmp" "$dst"
  echo "saved: $dst ($(wc -c < "$dst" | tr -d ' ') bytes)"
done

echo "fetch-test-media: all 7 files ready in $OUT_DIR"
