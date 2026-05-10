#!/usr/bin/env bash
#
# Instagram profile scraper — quick reference + one-liner runner.
#
# Usage:
#     ./run.sh login                       # one-time interactive login
#     ./run.sh <username>                  # download all posts (max 1000)
#     ./run.sh <username> <max-posts>      # cap to N posts
#     ./run.sh <username> <max-posts> --watch     # show the browser
#     ./run.sh <username> <max-posts> --slow      # slower delays (rate-limit safe)
#     ./run.sh <username> <max-posts> --reels     # only re-download reels (force)

set -euo pipefail

cd "$(dirname "$0")"

# Activate the venv this project uses.
if [[ ! -x venv/bin/python ]]; then
    echo "venv not found at ./venv — create it and install playwright first." >&2
    exit 1
fi
PY=venv/bin/python

case "${1:-}" in
    "")
        echo "Usage: $0 login            (one-time login)"
        echo "       $0 <username> [max-posts] [--watch] [--slow] [--reels]"
        exit 1
        ;;
    login)
        exec $PY ig_playwright.py login --state state.json
        ;;
esac

USER="$1"
MAX="${2:-1000}"
shift 2 2>/dev/null || shift 1

EXTRA=()
for arg in "$@"; do
    case "$arg" in
        --watch) EXTRA+=(--no-headless) ;;
        --slow)  EXTRA+=(--delay 1.0 --post-delay 5.0) ;;
        --reels) EXTRA+=(--reels-only) ;;
        *)       EXTRA+=("$arg") ;;
    esac
done

if [[ ! -f state.json ]]; then
    echo "state.json missing — run '$0 login' first." >&2
    exit 2
fi

exec $PY ig_playwright.py scrape "$USER" \
    --state state.json \
    --out images \
    --max-posts "$MAX" \
    "${EXTRA[@]}"
