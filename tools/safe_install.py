#!/usr/bin/env python3
"""Transactional FastLauncher installation and opt-in debloat (Android user 0).

Device-specific rollback is saved before changing HOME or a package state.
The previous APK is not backed up; restoring system settings does not reinstall it.
No verification, permission, accessibility, animation, or security setting is changed.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import uuid
import zipfile

## Isolated Python (-I) excludes the trusted script directory.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from tv import check_android_tv, checked_shell, connect, prop

ROOT = Path(__file__).resolve().parents[1]
APP = "com.fastlauncher.tv"
COMPONENT = APP + "/.MainActivity"
PKG = re.compile(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+\Z")
COMP = re.compile(r"([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)/([A-Za-z0-9_.$]+)\Z")
# Keep this small. A profile/list can only select these reviewed, nonessential candidates.
OPTIONAL_PACKAGES = frozenset({
    "com.google.android.feedback",
    "com.google.android.youtube.tvmusic",
    "com.google.android.videos",
    "com.google.android.play.games",
    "com.vestel.vestelreporter",
    "fusion.android.tv.demo",
})
HOME_QUERY = ("cmd package resolve-activity --brief --user 0 "
              "-a android.intent.action.MAIN -c android.intent.category.HOME")
ENABLE_COMMANDS = {0: "pm default-state", 1: "pm enable"}


def normalize_component(value):
    match = COMP.fullmatch(value.strip())
    if not match:
        raise ValueError(f"Componente HOME invalido: {value!r}")
    package, activity = match.groups()
    if activity.startswith("."):
        activity = package + activity
    if package in ("android", "com.android.intentresolver") or activity.endswith("ResolverActivity"):
        raise ValueError("No hay HOME predeterminado concreto; selecciona el original en Ajustes primero.")
    return package + "/" + activity


def parse_home(output):
    for line in reversed(output.splitlines()):
        line = line.strip()
        if COMP.fullmatch(line):
            return normalize_component(line)
    raise ValueError("Android no devolvio un HOME verificable. No se modificara.")


def parse_state(output):
    # dumpsys package User 0: ... installed=true ... enabled=0 ...
    for line in output.splitlines():
        if re.match(r"\s*User 0:\s", line):
            installed = re.search(r"\binstalled=(true|false)\b", line)
            enabled = re.search(r"\benabled=([0-4])\b", line)
            if installed and installed.group(1) == "true" and enabled:
                return int(enabled.group(1))
    raise ValueError("No se pudo determinar el estado exacto del paquete para el usuario 0.")


def read_debloat_lists(paths):
    pkgs = []
    for path in paths:
        for line in Path(path).read_text(encoding="utf-8-sig").splitlines():
            package = line.split("#", 1)[0].strip()
            if not package:
                continue
            if not PKG.fullmatch(package):
                raise ValueError(f"Paquete invalido en lista: {package!r}")
            if package not in OPTIONAL_PACKAGES:
                raise ValueError(f"Paquete no evaluado/protegido: {package}. No se desactiva.")
            if package not in pkgs:
                pkgs.append(package)
    return pkgs


def atomic_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix("." + uuid.uuid4().hex + ".tmp")
    try:
        with tmp.open("w", encoding="utf-8") as handle:
            json.dump(value, handle, indent=2, ensure_ascii=False)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            tmp.unlink()


class Installer:
    def __init__(self, dev, backup_dir=None):
        self.dev = dev
        # The Android ID is used only in a local hash, never logged or written in clear.
        android_id = self.shell("settings --user 0 get secure android_id").strip()
        serial = prop(dev, "ro.serialno")
        device = prop(dev, "ro.product.device")
        if not re.fullmatch(r"[a-fA-F0-9]{8,32}", android_id):
            raise RuntimeError("No se puede identificar de forma fiable la tele para su restauracion.")
        self.identity = hashlib.sha256(f"{android_id}|{serial}|{device}".encode()).hexdigest()
        self.path = Path(backup_dir if backup_dir else ROOT / "backup") / f"home-{self.identity[:24]}.json"
        self.state = None
        if self.path.is_file():
            self.state = json.loads(self.path.read_text(encoding="utf-8"))
            if self.state.get("version") != 1 or self.state.get("device") != self.identity:
                raise RuntimeError("La copia no coincide con esta tele.")
            normalize_component(self.state["original_home"])
            # Refuse unknown or unsafe values if a backup has been edited.
            for pkg, val in self.state.get("packages", {}).items():
                if pkg not in OPTIONAL_PACKAGES or type(val) is not int or val not in ENABLE_COMMANDS:
                    raise RuntimeError("Copia con paquetes o estados no reconocidos; no se aplica.")

    def shell(self, command, timeout=120):
        return checked_shell(self.dev, command, timeout=timeout)

    def home(self, package=None):
        if package and not PKG.fullmatch(package):
            raise ValueError("Paquete HOME invalido")
        return parse_home(self.shell(HOME_QUERY + (" " + package if package else "")))

    @staticmethod
    def fast_home():
        return normalize_component(COMPONENT)

    def package_state(self, pkg):
        return parse_state(self.shell("dumpsys package " + pkg))

    def installed(self):
        output = self.shell("pm list packages --user 0")
        return {line[8:].strip() for line in output.splitlines() if line.startswith("package:")}

    def persist(self):
        atomic_json(self.path, self.state)

    def baseline(self, current):
        if self.state is None:
            if current == self.fast_home():
                raise RuntimeError("FastLauncher ya es HOME pero no hay una copia v2. "
                                   "No se inventara un launcher anterior; usa --preview para actualizar "
                                   "o selecciona el launcher de fabrica antes de instalar como HOME.")
            self.state = {"version": 1, "device": self.identity, "original_home": current, "packages": {}}
            # Verify the original activity still resolves within its package.
            if self.home(current.split("/", 1)[0]) != current:
                raise RuntimeError("El HOME original no se puede resolver por paquete. No se modifica.")
            self.persist()
        elif current not in (self.fast_home(), self.state["original_home"]):
            raise RuntimeError("El HOME ha cambiado desde la copia de seguridad. Restaura/revisa primero.")

    def install_apk(self, apk):
        apk = Path(apk).resolve(strict=True)
        if apk.suffix.lower() != ".apk" or not zipfile.is_zipfile(apk):
            raise ValueError("Se necesita un APK valido.")
        with zipfile.ZipFile(apk) as archive:
            if "AndroidManifest.xml" not in archive.namelist():
                raise ValueError("El APK no contiene AndroidManifest.xml.")
        remote = "/data/local/tmp/fastlauncher-" + uuid.uuid4().hex + ".apk"
        try:
            self.dev.push(str(apk), remote, transport_timeout_s=300.0, read_timeout_s=300.0)
            out = self.shell(f"pm install -r -t --user 0 {remote}", timeout=300)
            if not re.search(r"(?m)^\s*Success\s*$", out) or APP not in self.installed():
                raise RuntimeError("Android no confirmo la instalacion de FastLauncher. No se modifica HOME.")
        finally:
            # Remove only this run's unique temporary file.
            self.shell("rm -f " + remote)
        if self.home(APP) != self.fast_home():
            raise RuntimeError("El APK no registra la actividad HOME esperada.")
        out = self.shell("am start -W --user 0 -a android.intent.action.MAIN "
                         "-c android.intent.category.HOME -n " + COMPONENT)
        if not re.search(r"(?mi)^\s*Status:\s*(?:ok|timeout)\s*$", out):
            raise RuntimeError("No se pudo abrir FastLauncher. Se conserva HOME anterior.")
        if re.search(r"(?mi)^\s*Status:\s*timeout\s*$", out):
            raise RuntimeError("La prueba de apertura de FastLauncher agoto tiempo.")

    def install(self, apk, packages=(), preview=False):
        if preview and packages:
            raise ValueError("El modo de prueba no admite debloat.")
        current = self.home() if not preview else None
        if preview:
            self.install_apk(apk)
            print("APK instalado y abierto en modo prueba; HOME original y paquetes no cambiados.")
            return
        self.baseline(current)
        try:
            self.install_apk(apk)
            self.shell("cmd package set-home-activity --user 0 " + COMPONENT)
            if self.home() != self.fast_home():
                raise RuntimeError("Android no confirmo FastLauncher como HOME.")
            print("FastLauncher es HOME; launcher original permanece habilitado.")
            self.debloat(packages)
        except Exception:
            print("Instalacion incompleta; intentando restaurar HOME y paquetes...", file=sys.stderr)
            try:
                self.restore()
            except Exception as rollback_error:
                print(f"Restauracion pendiente; ejecuta deshacer.ps1. {rollback_error}", file=sys.stderr)
            raise
        print("Instalacion confirmada. Pulsa Inicio en el mando. Copia de restauracion guardada en backup/.")

    def debloat(self, packages):
        if not packages:
            return
        if self.state is None or self.home() != self.fast_home():
            raise RuntimeError("Debloat requiere FastLauncher como HOME verificado y copia v2 existente.")
        live = self.installed()
        for pkg in packages:
            if pkg not in OPTIONAL_PACKAGES:
                raise ValueError(f"Paquete no evaluado/protegido: {pkg}")
            if pkg not in live:
                print(f"No instalado: {pkg}")
                continue
            # Verify HOME again before every package mutation.
            if self.home() != self.fast_home():
                raise RuntimeError("HOME ha cambiado, debloat detenido.")
            previous = self.package_state(pkg)
            if previous not in ENABLE_COMMANDS:
                print(f"Paquete ya desactivado; no se toca: {pkg}")
                continue
            if pkg not in self.state["packages"]:
                self.state["packages"][pkg] = previous
                self.persist()  # journal BEFORE mutation, even if a command is interrupted
            self.shell("pm disable-user --user 0 " + pkg)
            if self.package_state(pkg) != 3:
                raise RuntimeError(f"Android no confirmo la desactivacion de {pkg}")
            print(f"Desactivado (reversible): {pkg}")

    def restore(self):
        if not self.state:
            raise RuntimeError("No existe copia de esta tele. No se adivinara el HOME ni se habilitaran paquetes.")
        errors = []
        # Restore only packages actually journaled, with the original explicit/default state.
        for pkg, prev in self.state["packages"].items():
            try:
                self.shell(f"{ENABLE_COMMANDS[prev]} --user 0 {pkg}")
                if self.package_state(pkg) != prev:
                    raise RuntimeError("Estado posterior distinto a la copia.")
                print(f"Estado original restaurado: {pkg}")
            except Exception as e:
                errors.append(f"{pkg}: {e}")
        original = self.state["original_home"]
        try:
            if self.home(original.split("/", 1)[0]) != original:
                raise RuntimeError("La actividad original ya no se resuelve.")
            self.shell("cmd package set-home-activity --user 0 " + original)
            if self.home() != original:
                raise RuntimeError("Android no confirmo el HOME restaurado.")
            print("HOME original restaurado y verificado.")
        except Exception as e:
            errors.append(str(e))
        if errors:
            raise RuntimeError("Restauracion parcial. La copia se conserva: " + "; ".join(errors))
        archived = self.path.with_name(self.path.stem + "-restored-" + uuid.uuid4().hex[:8] + ".json")
        self.path.rename(archived)
        self.state = None
        print("Restauracion finalizada. El APK de FastLauncher queda instalado, no se cambian permisos ni ajustes ajenos.")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--install", type=Path, metavar="APK")
    mode.add_argument("--restore", action="store_true")
    mode.add_argument("--debloat-only", action="store_true")
    parser.add_argument("--preview", action="store_true", help="Instala y abre sin cambiar HOME")
    parser.add_argument("--list", action="append", default=[], metavar="FICHERO", help="Debloat opt-in con lista validada")
    args = parser.parse_args(argv)
    dev = None
    try:
        if args.restore and (args.list or args.preview):
            raise ValueError("--restore no admite --list ni --preview")
        if args.preview and not args.install:
            raise ValueError("--preview requiere --install")
        if args.debloat_only and not args.list:
            raise ValueError("--debloat-only requiere una lista expresa")
        packages = read_debloat_lists(args.list)
        if args.preview and packages:
            raise ValueError("El modo de prueba no admite debloat")
        dev = connect()
        if check_android_tv(dev) != 0:
            return 2
        installer = Installer(dev)
        if args.install:
            installer.install(args.install, packages, args.preview)
        elif args.restore:
            installer.restore()
        else:
            installer.debloat(packages)
        return 0
    except Exception as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1
    finally:
        if dev is not None:
            dev.close()


if __name__ == "__main__":
    sys.exit(main())
