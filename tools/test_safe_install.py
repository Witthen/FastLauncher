"""Mock tests; never connects to a TV. Run: python -B tools/test_safe_install.py"""
import pathlib
import re
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from safe_install import Installer, OPTIONAL_PACKAGES, parse_home, parse_state, read_debloat_lists
from tv import ShellError, checked_shell

FAST = "com.fastlauncher.tv/.MainActivity"
STOCK = "com.example.tvhome/.HomeActivity"
PKG = "com.google.android.feedback"
PRE_DISABLED = "com.google.android.videos"

class FakeTV:
    def __init__(self):
        self.home = STOCK
        self.packages = {PKG: 0, PRE_DISABLED: 3}
        self.calls = []
        self.fail_home = False
        self.fail_install = False
        self.fail_disable = False
        self.fail_restore = False

    def push(self, local, remote, **kwargs):
        self.calls.append("push")

    def command(self, cmd, timeout=120):
        self.calls.append(cmd)
        if cmd == "settings --user 0 get secure android_id":
            return "a1247890abcdef00"
        if cmd == "getprop ro.serialno":
            return "serial"
        if cmd == "getprop ro.product.device":
            return "fake-tv"
        if cmd.startswith("cmd package resolve-activity"):
            if cmd.endswith("com.example.tvhome"):
                return STOCK
            if cmd.endswith("com.fastlauncher.tv"):
                return FAST
            return self.home
        if cmd == "pm list packages --user 0":
            return "\n".join("package:" + p for p in self.packages)
        if cmd.startswith("pm install"):
            if self.fail_install:
                raise RuntimeError("installation failed")
            self.packages["com.fastlauncher.tv"] = 0
            return "Success"
        if cmd.startswith("rm -f"):
            return ""
        if cmd.startswith("am start"):
            return "Status: ok\nActivity: " + FAST
        if cmd.startswith("cmd package set-home-activity"):
            dest = cmd.split()[-1]
            if self.fail_home and "fastlauncher" in dest:
                return "Success"  # misleading Android output; home still stock
            if self.fail_restore and "example" in dest:
                raise RuntimeError("restore fails")
            self.home = dest
            return "Success"
        if cmd.startswith("dumpsys package"):
            p = cmd.split()[-1]
            return f"  User 0: installed=true hidden=false enabled={self.packages[p]}"
        if cmd.startswith("pm disable-user"):
            if self.fail_disable:
                raise RuntimeError("disable fails")
            self.packages[cmd.split()[-1]] = 3
            return "new state: disabled-user"
        if cmd.startswith("pm default-state"):
            self.packages[cmd.split()[-1]] = 0
            return "new state: default"
        if cmd.startswith("pm enable"):
            self.packages[cmd.split()[-1]] = 1
            return "new state: enabled"
        raise AssertionError(cmd)


class TransactionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = pathlib.Path(self.tmp.name)
        self.apk = self.path / "app.apk"
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", "fixture")
        self.dev = FakeTV()
        self.shell_patch = patch("safe_install.checked_shell", side_effect=lambda d, c, timeout=120: d.command(c, timeout))
        self.prop_patch = patch("safe_install.prop", side_effect=lambda d, name: d.command("getprop " + name))
        self.shell_patch.start()
        self.prop_patch.start()
        self.installer = Installer(self.dev, self.path)

    def tearDown(self):
        self.shell_patch.stop()
        self.prop_patch.stop()
        self.tmp.cleanup()

    def test_default_and_restore(self):
        self.installer.install(self.apk)
        self.assertIn("fastlauncher", self.dev.home)
        self.assertTrue(self.installer.path.exists())
        self.assertFalse(any(c.startswith("pm disable") for c in self.dev.calls))
        self.installer.restore()
        self.assertIn("tvhome", self.dev.home)
        self.assertFalse(self.installer.path.exists())

    def test_exact_package_state(self):
        self.installer.install(self.apk, [PKG, PRE_DISABLED])
        self.assertEqual(self.dev.packages[PKG], 3)
        self.assertEqual(self.dev.packages[PRE_DISABLED], 3)
        # Re-read from disk, as deshacer.ps1 does in a separate process.
        Installer(self.dev, self.path).restore()
        self.assertEqual(self.dev.packages[PKG], 0)
        self.assertEqual(self.dev.packages[PRE_DISABLED], 3)

    def test_explicit_enabled_state(self):
        self.dev.packages[PKG] = 1
        self.installer.install(self.apk, [PKG])
        self.installer.restore()
        self.assertEqual(self.dev.packages[PKG], 1)

    def test_home_failure_prevents_debloat(self):
        self.dev.fail_home = True
        with self.assertRaises(RuntimeError):
            self.installer.install(self.apk, [PKG])
        self.assertFalse(any(c.startswith("pm disable") for c in self.dev.calls))
        self.assertIn("tvhome", self.dev.home)

    def test_install_failure_prevents_home_change(self):
        self.dev.fail_install = True
        with self.assertRaises(RuntimeError):
            self.installer.install(self.apk)
        self.assertFalse(any(c == "cmd package set-home-activity --user 0 " + FAST for c in self.dev.calls))

    def test_preview_does_not_change_home_or_backup(self):
        self.installer.install(self.apk, preview=True)
        self.assertEqual(self.dev.home, STOCK)
        self.assertFalse(self.installer.path.exists())

    def test_no_guessing_original(self):
        self.dev.home = FAST
        with self.assertRaises(RuntimeError):
            self.installer.install(self.apk)
        self.assertNotIn("push", self.dev.calls)

    def test_rollback_on_debloat_failure(self):
        self.dev.fail_disable = True
        with self.assertRaises(RuntimeError):
            self.installer.install(self.apk, [PKG])
        self.assertEqual(self.dev.packages[PKG], 0)
        self.assertIn("tvhome", self.dev.home)

    def test_partial_rollback_keeps_backup(self):
        self.installer.install(self.apk, [PKG])
        self.dev.fail_restore = True
        with self.assertRaises(RuntimeError):
            self.installer.restore()
        self.assertTrue(self.installer.path.exists())

    def test_unreviewed_packages_rejected(self):
        self.installer.install(self.apk)
        with self.assertRaises(ValueError):
            self.installer.debloat(["com.google.android.marvin.talkback"])

class ParserTests(unittest.TestCase):
    def test_home_parse(self):
        self.assertEqual(parse_home("priority=0\n" + STOCK), "com.example.tvhome/com.example.tvhome.HomeActivity")
        with self.assertRaises(ValueError):
            parse_home("android/com.android.internal.app.ResolverActivity")
        with self.assertRaises(ValueError):
            parse_home("No activity found")

    def test_pkg_state_parse(self):
        self.assertEqual(parse_state("User 0: installed=true enabled=0"), 0)
        with self.assertRaises(ValueError):
            parse_state("User 10: installed=true enabled=0")

    def test_lists(self):
        root = pathlib.Path(__file__).resolve().parents[1]
        packages = read_debloat_lists([
            root/"perfiles/_base/debloat.txt",
            root/"perfiles/toshiba-emir-shandao/debloat.txt",
        ])
        self.assertTrue(set(packages).issubset(OPTIONAL_PACKAGES))

    def test_checked_shell(self):
        class FakeShell:
            def __init__(self, status, output, omit=False):
                self.status, self.output, self.omit = status, output, omit
            def shell(self, command, **kwargs):
                marker = re.search(r"(__FASTLAUNCHER_[a-f0-9]+__)", command).group(1)
                return self.output if self.omit else f"{self.output}\n{marker}{self.status}\n"
        self.assertEqual(checked_shell(FakeShell(0, "OK"), "echo hi"), "OK")
        for fake in (FakeShell(1,"failed"), FakeShell(0,"Failure [INSTALL_FAILED]",False), FakeShell(0,"incomplete",True)):
            with self.assertRaises(ShellError):
                checked_shell(fake, "pm install file.apk")


if __name__ == "__main__":
    unittest.main(verbosity=2)
