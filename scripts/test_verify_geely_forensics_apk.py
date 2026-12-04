"""Self-test for verify-geely-forensics-apk.py: every rejection rule fires on a crafted input.

Uses the real build outputs (run :shared:assembleGeelyUsb and :shared:packageGeelyForensicsHelper
first); skips if they are absent.  python3 -m unittest scripts/test_verify_geely_forensics_apk.py
"""
import importlib.util
import os
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SPEC = importlib.util.spec_from_file_location("gate", ROOT / "scripts/verify-geely-forensics-apk.py")
gate = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gate)

LIBS = ROOT / "shared/build/intermediates/merged_native_libs/geelyUsb/mergeGeelyUsbNativeLibs/out/lib"
USB_DEX = ROOT / "shared/build/generated/geelyUsbHelper/assets/geely-usb/helper.dex"
FORENSICS_DEX = ROOT / "shared/build/generated/geelyForensicsHelper/assets/geely-forensics/helper.dex"


@unittest.skipUnless(LIBS.is_dir() and USB_DEX.is_file() and FORENSICS_DEX.is_file(), "build outputs absent")
class GateTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.mkdtemp()
        self.entries = {}
        for abi in sorted(os.listdir(LIBS)):
            for name in sorted(os.listdir(LIBS / abi)):
                self.entries[f"lib/{abi}/{name}"] = (LIBS / abi / name).read_bytes()
        self.entries["assets/geely-usb/helper.dex"] = USB_DEX.read_bytes()
        self.entries["assets/geely-forensics/helper.dex"] = FORENSICS_DEX.read_bytes()
        self.entries["classes.dex"] = b"dex\n035\0app"

    def apk(self, name, entries):
        path = os.path.join(self.directory, name)
        with zipfile.ZipFile(path, "w") as archive:
            for entry, data in entries.items():
                archive.writestr(entry, data)
        return path

    def baseline(self):
        return {name: data for name, data in self.entries.items()
                if "diplay_forensics" not in name and "diplay_capture" not in name and "geely-forensics" not in name}

    def run_gate(self, candidate, baseline=None):
        return gate.verify(self.apk("candidate.apk", candidate), self.apk("baseline.apk", baseline or self.baseline()))

    def test_identical_protected_entries_and_declared_additions_pass(self):
        candidate = dict(self.entries, **{"classes.dex": b"dex\n035\0changed"})
        report = self.run_gate(candidate)
        self.assertTrue(report["pass"], report["problems"])
        self.assertEqual(report["protectedCount"], len([n for n in self.baseline() if n.endswith(".so")]) + 1)

    def test_a_changed_protected_library_fails(self):
        candidate = dict(self.entries)
        protected = next(name for name in self.baseline() if name.endswith(".so"))
        candidate[protected] = candidate[protected] + b"\0"
        report = self.run_gate(candidate)
        self.assertFalse(report["pass"])
        self.assertTrue(any(protected in problem for problem in report["problems"]))

    def test_a_changed_usb_helper_fails(self):
        candidate = dict(self.entries, **{"assets/geely-usb/helper.dex": USB_DEX.read_bytes() + b"x"})
        self.assertIn("protected entry changed: assets/geely-usb/helper.dex",
                      " ".join(self.run_gate(candidate)["problems"]))

    def test_undeclared_addition_and_removed_entry_fail(self):
        candidate = dict(self.entries, **{"assets/other.bin": b"x"})
        baseline = dict(self.baseline(), **{"res/raw/kept.bin": b"y"})
        problems = " ".join(self.run_gate(candidate, baseline)["problems"])
        self.assertIn("undeclared new entry: assets/other.bin", problems)
        self.assertIn("baseline entry removed: res/raw/kept.bin", problems)

    def test_missing_declared_addition_fails(self):
        candidate = {k: v for k, v in self.entries.items() if k != "assets/geely-forensics/helper.dex"}
        self.assertIn("declared addition missing: assets/geely-forensics/helper.dex",
                      " ".join(self.run_gate(candidate)["problems"]))

    def test_foreign_classes_in_either_helper_dex_fail(self):
        swapped = dict(self.entries)
        swapped["assets/geely-forensics/helper.dex"] = USB_DEX.read_bytes()
        problems = " ".join(self.run_gate(swapped)["problems"])
        self.assertIn("classes outside the forensics helper", problems)
        leaked = dict(self.entries)
        leaked["assets/geely-usb/helper.dex"] = FORENSICS_DEX.read_bytes()
        baseline = dict(self.baseline(), **{"assets/geely-usb/helper.dex": FORENSICS_DEX.read_bytes()})
        self.assertIn("contains forensics classes", " ".join(self.run_gate(leaked, baseline)["problems"]))

    def test_library_rules(self):
        library = self.entries["lib/armeabi-v7a/libdiplay_forensics.so"]
        problems, detail = gate.check_library("armeabi-v7a", library)
        self.assertEqual(problems, [])
        self.assertNotIn("unlinkat", detail["imports"])
        capture = self.entries["lib/armeabi-v7a/libdiplay_capture.so"]
        problems, detail = gate.check_library("armeabi-v7a", capture, library=gate.CAPTURE_LIBRARY)
        self.assertEqual(problems, [])
        self.assertIn("socket", detail["imports"])
        problems, _ = gate.check_library("armeabi-v7a", capture, allow=gate.CAPTURE_IMPORT_ALLOW - {"socket"}, library=gate.CAPTURE_LIBRARY)
        self.assertTrue(any("allow-list" in problem and "socket" in problem for problem in problems))
        problems, _ = gate.check_library("armeabi-v7a", capture)  # capture imports are NOT allowed in the app library
        self.assertTrue(any("allow-list" in problem for problem in problems))
        problems, _ = gate.check_library("x86", library)
        self.assertTrue(any("does not match x86" in problem for problem in problems))
        other = self.entries["lib/armeabi-v7a/libxcertplay_i2c.so"]
        problems, _ = gate.check_library("armeabi-v7a", other)
        self.assertTrue(any(problem.startswith("exports") for problem in problems))

    def test_unreadable_library_is_a_failure_not_a_crash(self):
        candidate = dict(self.entries, **{"lib/x86/libdiplay_forensics.so": b"\x7fELF garbage"})
        self.assertFalse(self.run_gate(candidate)["pass"])


if __name__ == "__main__":
    unittest.main()
