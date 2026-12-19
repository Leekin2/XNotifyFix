#!/usr/bin/env bash
# ==============================================================================
# Helper script to download/populate test fixtures for CI and local test runs
# Usage: ./tests/fetch_fixtures.sh [extra fetch_rom_jars.py options...]
#   e.g. ./tests/fetch_fixtures.sh --mirror <url> -w 8 --keep-payload
# ==============================================================================
set -e

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$DIR"

PYTHON=""
for cand in python3 python; do
    if command -v "$cand" >/dev/null 2>&1 \
        && "$cand" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
        PYTHON="$cand"
        break
    fi
done
if [ -z "$PYTHON" ]; then
    echo "[!] ERROR: Python 3.8+ (python3 or python) not found on PATH." >&2
    exit 1
fi

echo "[*] Resolving and populating test ROM fixtures..."
exec "$PYTHON" "$DIR/tests/fetch_rom_jars.py" --fetch all "$@"
