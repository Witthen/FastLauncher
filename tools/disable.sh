#!/usr/bin/env bash
# Debloat opt-in validado y con copia previa de la TV.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${TV_HOST:?Define TV_HOST con la IP de tu TV}"
LIST="${1:?usage: disable.sh <debloat list>}"
PY=tools/venv/bin/python
[ -x "$PY" ] || PY=tools/venv/Scripts/python.exe
[ -x "$PY" ] || { echo "Crea tools/venv e instala tools/requirements.txt"; exit 1; }
exec "$PY" -I tools/safe_install.py --debloat-only --list "$LIST"
