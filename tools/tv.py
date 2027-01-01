#!/usr/bin/env python3
"""Cliente ADB por Wi-Fi para Android TV. TV_HOST e IP; TV_PORT por defecto 5555."""
import argparse
import os
import re
import shlex
import sys
import uuid

KEYDIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "adbkey")
KEY = os.path.join(KEYDIR, "adbkey")


def get_signer():
    from adb_shell.auth.keygen import keygen
    from adb_shell.auth.sign_pythonrsa import PythonRSASigner
    os.makedirs(KEYDIR, exist_ok=True)
    if not os.path.exists(KEY):
        keygen(KEY)
    with open(KEY) as f:
        priv = f.read()
    with open(KEY + ".pub") as f:
        pub = f.read()
    return PythonRSASigner(pub, priv)


def connect(timeout=120):
    from adb_shell.adb_device import AdbDeviceTcp
    host = os.environ.get("TV_HOST")
    if not host:
        raise ValueError("Falta TV_HOST (la IP de la tele).")
    port = int(os.environ.get("TV_PORT", "5555"))
    dev = AdbDeviceTcp(host, port, default_transport_timeout_s=float(timeout))
    try:
        dev.connect(rsa_keys=[get_signer()], transport_timeout_s=float(timeout), auth_timeout_s=timeout)
    except Exception:
        dev.close()
        raise
    return dev


class ShellError(RuntimeError):
    def __init__(self, command, status, output):
        self.command = command
        self.status = status
        self.output = output
        super().__init__(f"Fallo el comando (codigo {status}): {command}\n{output}")


def checked_shell(dev, command, timeout=120):
    """ADB's legacy shell protocol has no exit-status field: use a unique trailer."""
    marker = "__FASTLAUNCHER_" + uuid.uuid4().hex + "__"
    # Separate shell ensures even an explicit 'exit' in the command returns a status.
    wrapped = f"sh -c {shlex.quote(command)}; __rc=$?; printf '\\n{marker}%s\\n' \"$__rc\""
    raw = dev.shell(wrapped, read_timeout_s=float(timeout)) or ""
    if not isinstance(raw, str):
        raw = raw.decode("utf-8", errors="replace")
    match = re.search(r"\r?\n" + re.escape(marker) + r"(\d+)\r?\n?\Z", raw)
    if not match:
        raise ShellError(command, "desconocido (respuesta incompleta)", raw)
    out = raw[:match.start()].rstrip("\r\n")
    status = int(match.group(1))
    # Some Android system commands print Failure/Error even with exit code zero.
    mutating = re.match(r"^\s*(?:pm\s+(?:install|enable|disable|disable-user|default-state|grant|revoke|uninstall)|cmd\s+package\s+set-home-activity|am\s+start)\b", command)
    semantic_error = mutating and re.search(
        r"(?mi)^\s*(?:Failure\b|Error:|Error\s+type|Exception occurred|Security exception|Unknown command)", out
    )
    if status or semantic_error:
        raise ShellError(command, status or 1, out)
    return out


def prop(dev, name):
    return checked_shell(dev, f"getprop {name}").strip()


def probe(dev):
    keys = (
        "ro.product.manufacturer", "ro.product.brand", "ro.product.model", "ro.product.device",
        "ro.build.version.release", "ro.build.version.sdk", "ro.build.display.id",
        "ro.build.fingerprint", "ro.build.version.fireos",
    )
    for k in keys:
        v = prop(dev, k)
        if v:
            print(f"{k} = {v}")
    feat = checked_shell(dev, "pm list features")
    print("leanback =", "feature:android.software.leanback" in feat)


def check_android_tv(dev):
    fire = prop(dev, "ro.build.version.fireos")
    brand = (prop(dev, "ro.product.brand") + " " + prop(dev, "ro.product.manufacturer")).lower()
    feat = checked_shell(dev, "pm list features")
    leanback = "feature:android.software.leanback" in feat
    sdk = prop(dev, "ro.build.version.sdk")
    print(f"marca = {prop(dev, 'ro.product.manufacturer')} {prop(dev, 'ro.product.model')}")
    print(f"android = {prop(dev, 'ro.build.version.release')} (sdk {sdk})")
    print(f"leanback = {leanback}")
    if fire or "amazon" in brand:
        print("INCOMPATIBLE: Fire OS / dispositivo Amazon.")
        return 2
    if not leanback:
        print("INCOMPATIBLE: falta Android TV / Google TV (leanback).")
        return 2
    try:
        if int(sdk or "0") < 26:
            raise ValueError
    except ValueError:
        print("INCOMPATIBLE: hace falta Android 8 (API 26) o superior.")
        return 2
    print("OK: Android TV / Google TV.")
    return 0


def main():
    args = sys.argv[1:]
    if args in (["--help"], ["-h"]):
        print("tv.py --probe | --check | --batch | --push LOCAL REMOTO | --pull REMOTO LOCAL | COMANDO")
        return 0
    try:
        dev = connect()
    except Exception as e:
        print(f"No se pudo conectar: {e}\nComprueba IP, misma Wi-Fi, depuracion y aceptacion del aviso.", file=sys.stderr)
        return 1
    try:
        if not args or args == ["--probe"]:
            probe(dev)
        elif args == ["--check"]:
            return check_android_tv(dev)
        elif args[0] == "--push" and len(args) == 3:
            dev.push(args[1], args[2], transport_timeout_s=300.0, read_timeout_s=300.0)
            print(f"enviado {args[1]} -> {args[2]}")
        elif args[0] == "--pull" and len(args) == 3:
            dev.pull(args[1], args[2], transport_timeout_s=300.0, read_timeout_s=300.0)
            print(f"traido {args[1]} -> {args[2]}")
        elif args == ["--batch"]:
            if hasattr(sys.stdin, "reconfigure"):
                sys.stdin.reconfigure(encoding="utf-8-sig")
            for line in sys.stdin:
                line = line.strip()
                if not line or line.startswith("#"):
                    continue
                print(f"$ {line}", flush=True)
                # Stops at the first failed command; never claims the remaining commands ran.
                out = checked_shell(dev, line)
                if out:
                    print(out, flush=True)
        elif args[0].startswith("--"):
            raise ValueError("Argumentos invalidos. Usa --help.")
        else:
            out = checked_shell(dev, " ".join(args))
            if out:
                print(out)
        return 0
    except Exception as e:
        print(str(e), file=sys.stderr)
        return 1
    finally:
        dev.close()


if __name__ == "__main__":
    sys.exit(main())
