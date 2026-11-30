#!/usr/bin/env bash
# Focused verification for the independent motion research package.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
MOTION_LAB_PYTHON="${MOTION_LAB_PYTHON:-$ROOT/.venv-motion/bin/python}"
if [[ ! -x "$MOTION_LAB_PYTHON" ]]; then
  printf 'Missing motion research environment. See research/README.md.\n' >&2
  exit 1
fi
"$MOTION_LAB_PYTHON" -m unittest discover -s research/tests -v
