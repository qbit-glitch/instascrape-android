#!/usr/bin/env bash
# Build the Linux rootfs that ships inside InstaScrape (Pattern B).
#
# Output: rootfs-debian-bookworm-slim-aarch64-v2.tar.xz
#
# Strategy: build a Docker image with debian-slim arm64 + python + playwright + Debian Chromium + our
# scraper sources, then `docker export` the container filesystem as the rootfs tarball.
# This works identically on macOS, Linux, and Windows-with-Docker — no host-side debootstrap,
# no chroot, no privileged mode.
#
# Output: $OUT_DIR/$TARBALL (default: mobile/rootfs/out/rootfs-debian-bookworm-slim-aarch64-v2.tar.xz)
#
# Notes:
#   * Debian Chromium is pre-installed so the app does not depend on Playwright's
#     browser CDN inside Android.
#   * Debian (not Alpine) — Chromium needs glibc.

set -euo pipefail

# ---------------- config ----------------

VERSION="${VERSION:-v2}"
DISTRO_TAG="bookworm-slim"
TARBALL="rootfs-debian-${DISTRO_TAG}-aarch64-${VERSION}.tar.xz"
IMAGE_TAG="instascrape/rootfs:${VERSION}"

REPO_ROOT="${REPO_ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/out}"
mkdir -p "$OUT_DIR"

# ---------------- helpers ----------------

log() { printf "\033[1;36m[build_rootfs]\033[0m %s\n" "$*"; }
err() { printf "\033[1;31m[build_rootfs]\033[0m %s\n" "$*" >&2; exit 1; }

command -v docker >/dev/null 2>&1 || err "docker not found in PATH"

# ---------------- prepare build context ----------------

CTX="$(mktemp -d)"
trap 'rm -rf "$CTX"' EXIT

cp "$REPO_ROOT/ig_playwright.py" "$CTX/"
cp "$REPO_ROOT/scrape_posts.py"  "$CTX/"

cat > "$CTX/Dockerfile" <<'DOCKERFILE'
# Build a Debian-bookworm-slim arm64 image with Python 3.11, Playwright, Debian
# Chromium, and our scraper. The bundle is larger, but first scrape works without
# relying on Playwright's browser CDN inside Android.
FROM --platform=linux/arm64 debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive

# Core runtime + Chromium.
RUN apt-get update && \
    apt-get install -y --no-install-recommends \
        python3 python3-pip python3-venv ca-certificates curl \
        chromium \
        libglib2.0-0 libnss3 libxcomposite1 libxdamage1 libxrandr2 \
        libxkbcommon0 libxshmfence1 libpango-1.0-0 libcairo2 libasound2 \
        libdbus-1-3 libatk1.0-0 libatk-bridge2.0-0 libcups2 libxss1 \
        libgbm1 fonts-liberation && \
    apt-get clean && rm -rf /var/lib/apt/lists/*

# Tell Playwright where to cache Chromium (matches the path Kotlin's ProotLauncher exports).
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/playwright-browsers

RUN mkdir -p /opt/scraper /opt/playwright-browsers && \
    pip3 install --no-cache-dir --break-system-packages playwright==1.59.0

COPY ig_playwright.py scrape_posts.py /opt/scraper/

# Sanity check that Python can import the scraper modules at build time.
RUN python3 -c "import sys; sys.path.insert(0, '/opt/scraper'); import scrape_posts, ig_playwright"
DOCKERFILE

# ---------------- build ----------------

log "Building arm64 image (this takes 5-15 min on first run)"
docker build --platform=linux/arm64 -t "$IMAGE_TAG" "$CTX"

# ---------------- export ----------------

log "Exporting container filesystem -> $TARBALL"
CID=$(docker create --platform=linux/arm64 "$IMAGE_TAG")
trap 'rm -rf "$CTX"; docker rm -f "$CID" >/dev/null 2>&1 || true' EXIT

# `docker export` gives us a tar stream of the container filesystem. We pipe through xz.
docker export "$CID" | xz -T0 -6 > "$OUT_DIR/$TARBALL"
docker rm "$CID" >/dev/null
trap 'rm -rf "$CTX"' EXIT

log "Wrote $OUT_DIR/$TARBALL"
ls -lh "$OUT_DIR/$TARBALL"

# ---------------- integrity ----------------

if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$OUT_DIR/$TARBALL"
else
    shasum -a 256 "$OUT_DIR/$TARBALL"
fi

log "Done. Next steps:"
log "  1. Upload $TARBALL as a GitHub Release asset."
log "  2. Edit RootfsBootstrap.kt:ROOTFS_URL to point at it."
log "  3. cd ../app && ./gradlew assembleDebug"
