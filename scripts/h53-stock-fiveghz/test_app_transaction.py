"""Real temporary-file contracts of the shipping root functions.

Run under Linux/WSL root. Files, chmod/chown, lstat/hardlinks, atomic rename and lock contention
are real. Only mount transitions and reboot/startup health are outside this host suite;
the tests do not claim to reproduce Android init, RF, CarPlay, or physical power loss.
"""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PAYLOAD = ROOT / "shared/src/main/assets/geely-stock-hotspot/maintenance.sh"
TEXT = PAYLOAD.read_text(encoding="utf-8")
FUNCTIONS = TEXT.split("# TRANSACTION_FUNCTIONS_BEGIN:", 1)[1].split("\n", 1)[1]
FUNCTIONS = FUNCTIONS.split("# TRANSACTION_FUNCTIONS_END", 1)[0]
PREFIX = """BB=bb_cmd
bb_cmd() { "$@"; }
hash() { sha256sum "$1" | awk '{print $1}'; }
put_no=0
owned_lock=0
nonce=0123456789abcdef0123456789abcdef
boot=01234567-89ab-cdef-0123-456789abcdef
"""


def run(code, *args):
    # Override only the Android mount boundary after loading shipping functions.
    # Its actual parser is covered separately by the legacy-platform suite.
    mount_adapter = '\nsystem_mount_identity() { our_mount=fixture; return 0; }\nwrite_mount=fixture::::\n'
    return subprocess.run(["/bin/sh", "-c", PREFIX + FUNCTIONS + mount_adapter + "\n" + code, "app-transaction-test", *map(str, args)],
                          capture_output=True, text=True, timeout=20)


@unittest.skipUnless(os.name == "posix" and hasattr(os, "geteuid") and os.geteuid() == 0,
                     "Requires Linux/WSL root for real uid0 file metadata")
class AppTransaction(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="h53-stockapp-contract-")
        self.root = Path(self.temp.name).resolve()
        self.assertTrue(self.root.name.startswith("h53-stockapp-contract-"))
        self.original = self.root / "original"
        self.target = self.root / "target"
        self.original.write_bytes(b"strict-original\0payload")
        self.target.write_bytes(b"candidate-content")
        self.sha = hashlib.sha256(self.original.read_bytes()).hexdigest()
        self.directory = self.root / "state"
        self.directory.mkdir(mode=0o700)

    def tearDown(self):
        self.temp.cleanup()

    def put(self, preamble="", sha=None):
        return run(preamble + '\natomic_put "$1" "$2" "$3" 600 0:0',
                   self.original, self.target, self.sha if sha is None else sha)

    def test_atomic_complete_content_and_mode(self):
        result = self.put()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.target.read_bytes(), self.original.read_bytes())
        self.assertEqual(self.target.stat().st_mode & 0o777, 0o600)

    def test_unknown_hash_preserves_original_target(self):
        before = self.target.read_bytes()
        self.assertNotEqual(self.put(sha="wrong").returncode, 0)
        self.assertEqual(self.target.read_bytes(), before)

    def test_symlink_destination_preserved(self):
        self.target.unlink()
        self.target.symlink_to(self.original)
        self.assertNotEqual(self.put().returncode, 0)
        self.assertTrue(self.target.is_symlink())

    def test_hardlink_destination_refused(self):
        self.target.unlink()
        os.link(self.original, self.target)
        self.assertNotEqual(self.put().returncode, 0)
        self.assertEqual(self.original.stat().st_nlink, 2)

    def test_hardlink_source_refused(self):
        os.link(self.original, self.root / "source-alias")
        self.assertNotEqual(self.put().returncode, 0)
        self.assertEqual(self.target.read_bytes(), b"candidate-content")

    def test_group_writable_destination_refused(self):
        self.target.chmod(0o666)
        self.assertNotEqual(self.put().returncode, 0)
        self.assertEqual(self.target.read_bytes(), b"candidate-content")

    def test_short_copy_never_renames_partial_target(self):
        result = self.put('cat() { head -c 4 "$@"; }')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.target.read_bytes(), b"candidate-content")

    def test_failed_rename_keeps_old_target(self):
        result = self.put('bb_cmd() { if [ "$1" = mv ]; then return 1; else "$@"; fi; }')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.target.read_bytes(), b"candidate-content")

    def test_owned_interrupted_temp_is_not_clobbered(self):
        result = self.put('echo unknown > "$2.stockapp-$boot-$nonce-$$-1"')
        self.assertEqual(result.returncode, 0, result.stderr)
        leftovers = list(self.root.glob("target.stockapp-*-1"))
        self.assertEqual(len(leftovers), 1)
        self.assertEqual(leftovers[0].read_text(), "unknown\n")

    def test_foreign_lock_is_not_removed(self):
        lock = self.root / "lock"
        lock.mkdir(mode=0o700)
        (lock / "owner").write_text("persistent:123:oldboot\n")
        (lock / "owner").chmod(0o600)
        result = run('LOCK="$1"; lock', lock)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((lock / "owner").read_text(), "persistent:123:oldboot\n")

    def test_malformed_our_prefix_is_not_reclaimed(self):
        lock = self.root / "lock"
        lock.mkdir(mode=0o700)
        bad = "stockapp:2:unexpected:11234567-89ab-cdef-0123-456789abcdef\n"
        (lock / "owner").write_text(bad)
        (lock / "owner").chmod(0o600)
        self.assertNotEqual(run('LOCK="$1"; lock', lock).returncode, 0)
        self.assertEqual((lock / "owner").read_text(), bad)

    def test_own_previous_boot_lock_can_be_reclaimed(self):
        lock = self.root / "lock"
        lock.mkdir(mode=0o700)
        (lock / "owner").write_text("stockapp:123:11234567-89ab-cdef-0123-456789abcdef\n")
        (lock / "owner").chmod(0o600)
        result = run('LOCK="$1"; lock && unlock', lock)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(lock.exists())

    def test_real_concurrent_second_writer_is_rejected(self):
        lock = self.root / "lock"
        code = PREFIX + FUNCTIONS + '\nLOCK="$1"; lock || exit 1; echo ready; read release; unlock\n'
        first = subprocess.Popen(["/bin/sh", "-c", code, "first-writer", str(lock)],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            self.assertEqual(first.stdout.readline(), "ready\n")
            second = run('LOCK="$1"; lock', lock)
            self.assertNotEqual(second.returncode, 0)
            first.stdin.write("release\n")
            first.stdin.flush()
            stdout, stderr = first.communicate(timeout=5)
            self.assertEqual(first.returncode, 0, stderr)
            self.assertFalse(lock.exists())
        finally:
            if first.poll() is None:
                first.kill()
                first.communicate()

    def success_fixture(self):
        hook_original = self.directory / "hook.original"
        hook_original.write_bytes(b"original-hook")
        live = self.root / "live-hook"
        live.write_bytes(b"recovery-wrapper")
        (self.directory / "phase").write_text("recovering\n")
        return live, hashlib.sha256(hook_original.read_bytes()).hexdigest()

    def test_terminal_metadata_failure_does_not_remove_recovery_owner(self):
        live, hook_hash = self.success_fixture()
        code = r'''
D="$1"; HOOKFILE="$2"; HOOK="$3"; wanted=candidate; ORIG=original
rw() { return 0; }; ro() { return 0; }
phase() { return 1; }
record_success
'''
        result = run(code, self.directory, live, hook_hash)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(live.read_bytes(), b"recovery-wrapper")
        self.assertEqual((self.directory / "phase").read_text(), "recovering\n")

    def test_cleanup_failure_leaves_reentrant_terminal_before_hook_change(self):
        live, hook_hash = self.success_fixture()
        code = r'''
D="$1"; HOOKFILE="$2"; HOOK="$3"; wanted=candidate; ORIG=original
rw() { return 1; }; ro() { return 0; }
record_success
'''
        result = run(code, self.directory, live, hook_hash)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(live.read_bytes(), b"recovery-wrapper")
        self.assertEqual((self.directory / "phase").read_text(), "committed\n")
        self.assertEqual((self.directory / "accepted-boot").read_text().strip(),
                         "01234567-89ab-cdef-0123-456789abcdef")

    def test_success_records_terminal_then_restores_original_hook(self):
        live, hook_hash = self.success_fixture()
        code = r'''
D="$1"; HOOKFILE="$2"; HOOK="$3"; wanted=candidate; ORIG=original
rw() { return 0; }; ro() { return 0; }
record_success
'''
        result = run(code, self.directory, live, hook_hash)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.directory / "phase").read_text(), "committed\n")
        self.assertEqual(live.read_bytes(), b"original-hook")

    def test_readonly_failure_after_hook_rename_is_failure(self):
        live, hook_hash = self.success_fixture()
        code = r'''
D="$1"; HOOKFILE="$2"; HOOK="$3"; wanted=candidate; ORIG=original
rw() { return 0; }; ro() { return 1; }
record_success
'''
        result = run(code, self.directory, live, hook_hash)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(live.read_bytes(), b"original-hook")
        self.assertEqual((self.directory / "phase").read_text(), "committed\n")


if __name__ == "__main__":
    unittest.main()
