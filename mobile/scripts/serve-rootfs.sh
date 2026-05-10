#!/usr/bin/env bash
# Serve the rootfs tarball for local emulator testing.
#
# The Android emulator can reach the host's loopback at 10.0.2.2; this script binds
# Python's http.server to all interfaces so the emulator can fetch from
# http://10.0.2.2:8765/rootfs-...tar.xz
#
# Stop with Ctrl-C.
set -euo pipefail
cd "$(dirname "$0")/../rootfs/out"
PORT="${PORT:-8765}"
echo "Serving $(pwd) on port $PORT — emulator URL: http://10.0.2.2:$PORT/"
ls -la *.tar.xz 2>/dev/null || { echo "no tarball found; run mobile/rootfs/build_rootfs.sh first" >&2; exit 1; }
exec python3 -m http.server "$PORT" --bind 0.0.0.0
