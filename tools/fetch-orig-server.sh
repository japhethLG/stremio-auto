#!/usr/bin/env bash
# Downloads the official Stremio streaming server (server.js) into reference/stremio-server/
# for running OriginalServerParityTest differential tests.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/reference/stremio-server/server.js"
mkdir -p "$(dirname "$OUT")"
if [ ! -s "$OUT" ]; then
  echo "Downloading Stremio server.js v4.20.8..."
  curl -fsSL "https://dl.strem.io/server/v4.20.8/desktop/server.js" -o "$OUT"
fi
ls -lh "$OUT"
