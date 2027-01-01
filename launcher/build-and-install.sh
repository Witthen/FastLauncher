#!/usr/bin/env bash
# Camino seguro Linux/macOS. TV_HOST=192.168.1.50 ./launcher/build-and-install.sh [APK]
# Si no se pasa APK, compila desde el codigo (JAVA_HOME / ANDROID_HOME configurados).
set -euo pipefail
cd "$(dirname "$0")/.."
: "${TV_HOST:?Define TV_HOST con la IP de tu TV}"
PY=tools/venv/bin/python
[ -x "$PY" ] || PY=tools/venv/Scripts/python.exe
[ -x "$PY" ] || { echo "python3 -m venv tools/venv && tools/venv/bin/pip install -r tools/requirements.txt"; exit 1; }
APK="${1:-}"
if [ -z "$APK" ]; then
  (cd launcher && ./gradlew assembleDebug --console=plain)
  APK=launcher/app/build/outputs/apk/debug/app-debug.apk
fi
exec "$PY" -I tools/safe_install.py --install "$APK"
