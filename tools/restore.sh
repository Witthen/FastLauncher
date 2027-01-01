#!/usr/bin/env bash
# Restaura solo los cambios realmente guardados en la copia v2 de esta TV.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${TV_HOST:?Define TV_HOST con la IP de tu TV}"
PY=tools/venv/bin/python
[ -x "$PY" ] || PY=tools/venv/Scripts/python.exe
[ -x "$PY" ] || { echo "Crea tools/venv e instala tools/requirements.txt"; exit 1; }
exec "$PY" -I tools/safe_install.py --restore
