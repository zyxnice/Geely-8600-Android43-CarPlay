"""Host regressions for real file operations and fail-closed shell results.

Run on Linux/WSL with Python 3. These tests extract the shipping functions;
they do not emulate successful vehicle mounts, wireless service or reboot.
"""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent
GUARD = (ROOT / "boot-guard.sh").read_text(encoding="utf-8")
INSTALLER = (ROOT / "persistent-install.sh").read_text(encoding="utf-8")


def between(text, start, end):
    return text[text.index(start):text.index(end)]


ATOMIC = between(GUARD, "atomic_put() {", "\nrestore_pair() {")
RELEASE = between(INSTALLER, "unlock() {", "\ntarget || exit 2")
MOUNT = between(INSTALLER, "mount_count() {", "\ntarget() {")
CLOCK = between(GUARD, "    start=$(now)", '    echo "$boot:$$:$end"')
PREFIX = """BB=bb_cmd
bb_cmd() { "$@"; }
hash() { sha256sum "$1" | awk '{print $1}'; }
put_no=0
boot=host-regression-boot
"""


def shell(code, *args):
    return subprocess.run(["/bin/sh", "-c", code, "safety-test", *map(str, args)],
                          capture_output=True, text=True, timeout=30)


@unittest.skipUnless(os.name == "posix", "Run this host suite under Linux/WSL")
class DeploymentSafety(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="h53-safety-")
        self.root = Path(self.temp.name)
        self.original = self.root / "original"
        self.target = self.root / "target"
        self.original.write_bytes(b"complete-original\0content")
        self.candidate = b"complete-candidate\0content"
        self.target.write_bytes(self.candidate)
        self.sha = hashlib.sha256(self.original.read_bytes()).hexdigest()

    def tearDown(self):
        # Only the TemporaryDirectory created by this test is cleaned up.
        self.temp.cleanup()

    def put(self, extra="", digest=None):
        return shell(PREFIX + ATOMIC + "\n" + extra +
                     '\natomic_put "$1" "$2" "$3" 600 "$(id -u):$(id -g)"',
                     self.original, self.target, self.sha if digest is None else digest)

    def test_complete_atomic_restore(self):
        result = self.put()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.target.read_bytes(), self.original.read_bytes())
        self.assertEqual(self.target.stat().st_mode & 0o777, 0o600)

    def test_interrupted_slot_is_preserved_and_skipped(self):
        result = self.put('echo interrupted > "$2.stock5g-$boot-$$-1"')
        self.assertEqual(result.returncode, 0, result.stderr)
        leftovers = list(self.root.glob("target.stock5g-*-1"))
        self.assertEqual(len(leftovers), 1)
        self.assertEqual(leftovers[0].read_text(), "interrupted\n")
        self.assertEqual(self.target.read_bytes(), self.original.read_bytes())

    def test_wrong_hash_does_not_replace_target(self):
        self.assertNotEqual(self.put(digest="wrong").returncode, 0)
        self.assertEqual(self.target.read_bytes(), self.candidate)

    def test_symlink_target_is_not_followed(self):
        self.target.unlink()
        self.target.symlink_to(self.original)
        self.assertNotEqual(self.put().returncode, 0)
        self.assertEqual(hashlib.sha256(self.original.read_bytes()).hexdigest(), self.sha)

    def test_readonly_remount_failure_changes_exit_status(self):
        result = shell('ro() { return 1; }\nLOCK="$1/absent-lock"\n' + RELEASE +
                       '\ntrap release EXIT\nexit 0', self.root)
        self.assertEqual(result.returncode, 1)

    def test_unlock_removes_only_its_own_persistent_lock(self):
        result = shell('LOCK="$1/lock"\nboot=test-boot\n' + RELEASE +
                       '\nmkdir "$LOCK"\necho "persistent:$$:$boot" > "$LOCK/owner"\n'
                       'unlock && [ ! -e "$LOCK" ]', self.root)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_unlock_preserves_foreign_lock(self):
        result = shell('LOCK="$1/lock"\nboot=test-boot\n' + RELEASE +
                       '\nmkdir "$LOCK"\necho foreign-owner > "$LOCK/owner"\n'
                       'unlock; result=$?\n[ "$result" != 0 ] && '
                       '[ "$(cat "$LOCK/owner")" = foreign-owner ]', self.root)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_unknown_mount_read_is_not_zero(self):
        result = shell('BB=bb_cmd\nbb_cmd() { echo 0; return 2; }\n' + MOUNT + "\nmount_count")
        self.assertNotEqual(result.returncode, 0)

    def test_invalid_mount_count_is_rejected(self):
        result = shell('BB=bb_cmd\nbb_cmd() { echo unknown; }\n' + MOUNT + "\nmount_count")
        self.assertNotEqual(result.returncode, 0)

    def test_unknown_initial_clock_defaults_to_recovery(self):
        for value in ("", "unknown"):
            with self.subTest(value=value):
                result = shell('now() { echo "$1"; }\n' +
                               CLOCK.replace("start=$(now)", 'start=$(now "$1")') +
                               '\n[ "$end" = 0 ]', value)
                self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == "__main__":
    unittest.main()
