"""Shipping H53 maintenance compatibility checks under Linux/WSL root.

Metadata uses real temporary files, owners, modes and hardlinks. The host BusyBox
adapter deliberately rejects stat, and the shell printf is unavailable. mountinfo
inputs below are explicit OS-data fixtures, not real mounts or namespace proof.
These tests neither connect to a vehicle nor establish Android/CarPlay acceptance.
"""
import hashlib
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
SOURCE = (REPO / "shared/src/main/assets/geely-stock-hotspot/maintenance.sh").read_text(encoding="utf-8")
LIBRARY = SOURCE.split("\ntarget || exit 2", 1)[0]
SYSTEM_RO = "21 1 179:5 / /system ro,relatime - ext4 /dev/block/mmcblk0p5 ro,barrier=1,data=ordered"
SYSTEM_RW = SYSTEM_RO.replace("ro,", "rw,")
OTHER = "1 0 0:1 / / rw,relatime - rootfs rootfs rw\n"


@unittest.skipUnless(os.name == "posix" and hasattr(os, "geteuid") and os.geteuid() == 0,
                     "Run under Linux/WSL root; no real device mounts are exercised")
class LegacyPlatform(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="h53-stockapp-legacy-")
        self.root = Path(self.temp.name)
        self.file = self.root / "real file with spaces"
        self.file.write_bytes(b"real-metadata-file\n")
        self.file.chmod(0o600)
        self.private = self.root / "private"
        self.private.mkdir(mode=0o700)
        self.ours = self.root / "self.mountinfo"
        self.init = self.root / "init.mountinfo"

    def tearDown(self):
        self.temp.cleanup()

    def shell(self, command, ls_fixture=None, proc_fixture=False, ls_exit=0, mount_effect="", ls_target=""):
        listing = self.root / "ls.fixture"
        if ls_fixture is not None:
            listing.write_text(ls_fixture, encoding="ascii")
        setup = "\n".join(k + "=" + shlex.quote(str(v)) for k, v in {
            "D": self.private, "TEST_FILE": self.file,
            "SELF_INFO": self.ours, "INIT_INFO": self.init,
            "LS_FIXTURE": listing if ls_fixture is not None else "",
            "LS_TARGET": ls_target,
            "LS_EXIT": ls_exit, "MOUNT_EFFECT": mount_effect,
            "PROC_ROOT": self.root / "proc", "REMOUNT_LOG": self.root / "remounts",
            "LOCK": self.root / "lock", "boot": "01234567-89ab-cdef-0123-456789abcdef",
            "NETD": self.root / "proc/self/root/system/bin/netd",
            "HOOKFILE": self.root / "proc/self/root/system/etc/install-recovery.sh",
        }.items())
        # OS adapter: keep actual ls/awk/file semantics; do not pretend to run BB
        # 1.15. A stat call or bare shell printf must fail, as on the target.
        adapter = r'''
BB=legacy_bb
legacy_bb() {
    case "$1" in
        stat) echo 'stat unavailable on H53' >&2; return 127 ;;
        ls)
            if [ -n "$LS_FIXTURE" ] && { [ -z "$LS_TARGET" ] || [ "$3" = "$LS_TARGET" ]; }; then
                command cat "$LS_FIXTURE"; return "$LS_EXIT"
            else command "$@"; fi ;;
        mount)
            # Explicit OS adapter: only edit synthetic mountinfo; never mount.
            [ -n "$MOUNT_EFFECT" ] || return 125
            echo "$*" >> "$REMOUNT_LOG"
            case "$MOUNT_EFFECT" in
                fail) return 9 ;;
                rw) command sed -i 's/ro,/rw,/g' "$PROC_ROOT/self/mountinfo" "$PROC_ROOT/1/mountinfo" ;;
                *) return 125 ;;
            esac ;;
        *) command "$@" ;;
    esac
}
printf() { echo 'shell printf unavailable on H53' >&2; return 127; }
'''
        # Only external proc paths are mapped; shipping function bodies and
        # their shell existence/readlink/hash checks execute unchanged.
        library = LIBRARY.replace("/proc/", str(self.root / "proc") + "/") if proc_fixture else LIBRARY
        return subprocess.run(["/bin/sh", "-c", library + "\n" + setup + "\n" + adapter + "\n" + command],
                              capture_output=True, text=True, timeout=10)

    def prepare_mount_views(self, namespace="missing"):
        """Explicit proc OS fixtures; no mounts or namespace changes occur."""
        proc = self.root / "proc"
        for view in ("self", "1"):
            base = proc / view
            (base / "ns").mkdir(parents=True)
            (base / "mountinfo").write_text(OTHER + SYSTEM_RO + "\n", encoding="ascii")
            (base / "mounts").write_text("/dev/block/mmcblk0p5 /system ext4 ro,relatime 0 0\n", encoding="ascii")
            for path in ("system/bin/netd", "system/etc/install-recovery.sh"):
                target = base / "root" / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(path.encode("ascii"))
                target.chmod(0o600)
            if namespace != "missing":
                (base / "ns/mnt").symlink_to("mnt:[4026531840]")
        (proc / "mounts").write_text((proc / "self/mounts").read_text(), encoding="ascii")
        return proc

    def check_mounts_clear(self, accepted):
        result = self.shell("mounts_clear", proc_fixture=True)
        if accepted:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

    def assert_ok(self, command):
        result = self.shell(command)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("unavailable on H53", result.stderr)
        return result

    def assert_denied(self, command):
        result = self.shell(command)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("unavailable on H53", result.stderr)

    def mount_case(self, ours=SYSTEM_RO, init=None, mode="ro", accepted=False):
        self.ours.write_text(OTHER + ours + "\n", encoding="ascii")
        self.init.write_text(OTHER + (ours if init is None else init) + "\n", encoding="ascii")
        command = 'system_mount_identity "$SELF_INFO" "$INIT_INFO" ' + shlex.quote(mode)
        if accepted:
            self.assert_ok(command)
        else:
            self.assert_denied(command)

    def test_metadata_real_file_without_stat_or_shell_printf(self):
        result = self.assert_ok('metadata "$TEST_FILE"')
        self.assertEqual(result.stdout.strip(), "0:1:-rw-------")

    def test_metadata_reports_real_hardlink_count(self):
        os.link(self.file, self.root / "second-name")
        self.assertEqual(self.assert_ok('metadata "$TEST_FILE"').stdout.strip(), "0:2:-rw-------")

    def test_metadata_reports_nonroot_owner(self):
        os.chown(self.file, 12345, 12345)
        self.assertEqual(self.assert_ok('metadata "$TEST_FILE"').stdout.strip(), "12345:1:-rw-------")

    def test_metadata_missing_file_fails(self):
        self.file.unlink()
        self.assert_denied('metadata "$TEST_FILE"')

    def test_metadata_rejects_malformed_ls_modes(self):
        # Explicit ls-output fixtures exercise parser rejection, separate from
        # the real filesystem metadata checks above.
        for mode in ("-rwxrwxrwz", "-rw-------+", "rw-------", "?rw-------"):
            with self.subTest(mode=mode):
                result = self.shell('metadata "$TEST_FILE"', mode + " 1 0 0 9 Dec 8 12:00 file\n")
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_metadata_rejects_malformed_owner_link_or_multiline_listing(self):
        for listing in ("-rw------- 0 0 0 9 Dec 8 12:00 file\n",
                        "-rw------- x 0 0 9 Dec 8 12:00 file\n",
                        "-rw------- 1 root 0 9 Dec 8 12:00 file\n",
                        "-rw------- 1 0 0 9 Dec 8 12:00 file\nextra\n"):
            with self.subTest(listing=listing):
                result = self.shell('metadata "$TEST_FILE"', listing)
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(result.stdout, "", "Rejected listing must not emit a valid-looking first record")

    def assert_metadata_failure_blocks_consumers(self, extra_line="", ls_exit=0, mode_override=None):
        lock = self.root / "lock"
        lock.mkdir(mode=0o700)
        owner = lock / "owner"
        owner.write_text("stockapp:777:11234567-89ab-cdef-0123-456789abcdef\n", encoding="ascii")
        owner.chmod(0o600)
        destination = self.root / "untouched-target"
        expected = hashlib.sha256(self.file.read_bytes()).hexdigest()
        for command, mode, path in (("private_root", "drwx------", self.private), ("lock", "drwx------", lock),
                              ('atomic_put "$TEST_FILE" ' + shlex.quote(str(destination)) +
                               " " + expected + " 600 0:0", "-rw-------", self.file)):
            with self.subTest(consumer=command):
                listing = (mode_override or mode) + " 1 0 0 9 Dec 8 12:00 file\n" + extra_line
                # Only the first object's ls fails; other real metadata remains
                # valid, so a later unrelated failure cannot hide a bypass.
                result = self.shell(command, ls_fixture=listing, ls_exit=ls_exit, ls_target=path)
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(result.stdout, "", "Invalid metadata must not emit an accepted record")
                self.assertFalse(destination.exists())
                self.assertEqual(list(self.root.glob("untouched-target.stockapp-*")), [])
                self.assertEqual(owner.read_text(), "stockapp:777:11234567-89ab-cdef-0123-456789abcdef\n")

    def test_valid_first_ls_line_followed_by_second_line_blocks_all_consumers(self):
        # ls succeeds; the parser itself must reject the second line and return
        # failure without leaking the valid-looking first record.
        self.assert_metadata_failure_blocks_consumers(extra_line="second-line\n")

    def test_valid_ls_output_with_failed_exit_blocks_all_consumers(self):
        self.assert_metadata_failure_blocks_consumers(ls_exit=9)

    def test_invalid_permission_positions_block_all_consumers(self):
        self.assert_metadata_failure_blocks_consumers(mode_override="-rrrrrrrrr")

    def test_put_text_uses_busybox_printf_without_stat(self):
        self.assert_ok('put_text phase legacy-compatible')
        target = self.private / "phase"
        self.assertEqual(target.read_bytes(), b"legacy-compatible\n")
        self.assertEqual(target.stat().st_mode & 0o777, 0o600)

    def test_regular_accepts_private_root_file(self):
        self.assert_ok('regular "$TEST_FILE"')

    def test_regular_accepts_readable_executable_root_file(self):
        self.file.chmod(0o755)
        self.assert_ok('regular "$TEST_FILE"')

    def test_regular_rejects_group_writable(self):
        self.file.chmod(0o620)
        self.assert_denied('regular "$TEST_FILE"')

    def test_regular_rejects_other_writable(self):
        self.file.chmod(0o602)
        self.assert_denied('regular "$TEST_FILE"')

    def test_regular_rejects_hardlinked_file(self):
        os.link(self.file, self.root / "second-name")
        self.assert_denied('regular "$TEST_FILE"')

    def test_regular_rejects_symlink(self):
        link = self.root / "link"
        link.symlink_to(self.file)
        self.assert_denied("regular " + shlex.quote(str(link)))

    def test_regular_rejects_nonroot_owner(self):
        os.chown(self.file, 12345, 12345)
        self.assert_denied('regular "$TEST_FILE"')

    def test_regular_rejects_directory(self):
        self.assert_denied('regular "$D"')

    def test_private_root_accepts_real_root_0700(self):
        self.assert_ok("private_root")

    def test_private_root_rejects_nonprivate_mode(self):
        self.private.chmod(0o750)
        self.assert_denied("private_root")

    def test_private_root_rejects_nonroot_owner(self):
        os.chown(self.private, 12345, 12345)
        self.assert_denied("private_root")

    def test_private_root_rejects_symlink(self):
        actual = self.root / "actual-private"
        self.private.rename(actual)
        self.private.symlink_to(actual, target_is_directory=True)
        self.assert_denied("private_root")

    def test_identity_accepts_old_kernel_without_optional_fields(self):
        self.mount_case(accepted=True)

    def test_identity_accepts_matching_propagation_fields(self):
        self.mount_case(SYSTEM_RO.replace(" - ext4", " shared:1 master:2 - ext4"), accepted=True)

    def test_identity_accepts_both_writable_when_requested(self):
        self.mount_case(SYSTEM_RW, mode="rw", accepted=True)

    def test_identity_rejects_missing_system(self):
        self.mount_case("")

    def test_identity_rejects_duplicate_system(self):
        self.mount_case(SYSTEM_RO + "\n" + SYSTEM_RO)

    def test_identity_rejects_child_mount_in_either_view(self):
        child = "22 21 0:7 / /system/bin ro - tmpfs tmpfs ro"
        for ours, init in ((SYSTEM_RO + "\n" + child, SYSTEM_RO),
                           (SYSTEM_RO, SYSTEM_RO + "\n" + child)):
            with self.subTest(ours=ours):
                self.mount_case(ours, init)

    def test_identity_does_not_confuse_similar_system_prefix(self):
        self.mount_case(SYSTEM_RO + "\n22 1 0:7 / /system-other ro - tmpfs tmpfs ro", accepted=True)

    def test_identity_rejects_different_mount_id(self):
        self.mount_case(init=SYSTEM_RO.replace("21 1 ", "22 1 "))

    def test_identity_rejects_different_parent(self):
        self.mount_case(init=SYSTEM_RO.replace("21 1 ", "21 2 "))

    def test_identity_rejects_different_device(self):
        self.mount_case(init=SYSTEM_RO.replace("179:5", "179:6"))

    def test_identity_rejects_different_root(self):
        self.mount_case(init=SYSTEM_RO.replace("179:5 / ", "179:5 /subdir "))

    def test_identity_rejects_different_filesystem(self):
        self.mount_case(init=SYSTEM_RO.replace("ext4", "ext3"))

    def test_identity_rejects_different_source(self):
        self.mount_case(init=SYSTEM_RO.replace("mmcblk0p5", "mmcblk0p6"))

    def test_identity_rejects_equal_but_wrong_target_identity(self):
        for old, new in (("179:5", "179:6"), ("179:5 / ", "179:5 /bind "),
                         ("ext4", "tmpfs"), ("mmcblk0p5", "mmcblk0p6")):
            with self.subTest(field=old):
                self.mount_case(SYSTEM_RO.replace(old, new))

    def test_identity_rejects_different_propagation(self):
        self.mount_case(SYSTEM_RO.replace(" - ext4", " shared:1 - ext4"),
                        SYSTEM_RO.replace(" - ext4", " shared:2 - ext4"))

    def test_identity_rejects_different_mount_flags(self):
        self.mount_case(init=SYSTEM_RO.replace("ro,relatime", "ro,nosuid,relatime"))

    def test_identity_rejects_different_super_options(self):
        self.mount_case(init=SYSTEM_RO.replace("barrier=1", "barrier=0"))

    def test_identity_rejects_one_side_writable(self):
        self.mount_case(SYSTEM_RO, SYSTEM_RW)
        self.mount_case(SYSTEM_RW, SYSTEM_RO, mode="rw")

    def test_identity_requires_requested_mode_in_both_option_columns(self):
        for line, mode in ((SYSTEM_RO.replace("ro,barrier", "rw,barrier"), "ro"),
                           (SYSTEM_RW.replace("rw,barrier", "ro,barrier"), "rw"),
                           (SYSTEM_RO, "rw"), (SYSTEM_RW, "ro")):
            with self.subTest(line=line, mode=mode):
                self.mount_case(line, mode=mode)

    def test_identity_rejects_unknown_expected_mode(self):
        self.mount_case(mode="anything")

    def test_identity_rejects_malformed_system_records(self):
        malformed = (
            "21 1 179:5 / /system ro,relatime ext4 /dev/block/mmcblk0p5 ro",
            "21 1 179:5 / /system ro,relatime - ext4 /dev/block/mmcblk0p5",
            SYSTEM_RO + " unexpected",
            SYSTEM_RO.replace("21 1 ", "bad 1 "),
            SYSTEM_RO.replace("21 1 ", "21 bad "),
            SYSTEM_RO.replace("179:5", "179:x"),
            SYSTEM_RO.replace("ro,relatime", "ro,rw,relatime"),
        )
        for line in malformed:
            with self.subTest(line=line):
                self.mount_case(line)

    def test_identity_rejects_missing_mountinfo_input(self):
        self.ours.write_text(OTHER + SYSTEM_RO + "\n", encoding="ascii")
        self.assert_denied('system_mount_identity "$SELF_INFO" "$INIT_INFO" ro')

    def test_mounts_clear_accepts_both_namespace_entries_missing(self):
        self.prepare_mount_views()
        self.check_mounts_clear(True)

    def test_mounts_clear_accepts_matching_namespace_links(self):
        self.prepare_mount_views(namespace="same")
        self.check_mounts_clear(True)

    def test_mounts_clear_rejects_one_namespace_link_missing(self):
        proc = self.prepare_mount_views(namespace="same")
        (proc / "1/ns/mnt").unlink()
        self.check_mounts_clear(False)

    def test_mounts_clear_rejects_different_namespace_links(self):
        proc = self.prepare_mount_views(namespace="same")
        (proc / "1/ns/mnt").unlink()
        (proc / "1/ns/mnt").symlink_to("mnt:[4026539999]")
        self.check_mounts_clear(False)

    def test_mounts_clear_rejects_existing_unreadable_namespace_type(self):
        proc = self.prepare_mount_views()
        # A regular file is an unknown namespace object, not old-kernel absence.
        (proc / "1/ns/mnt").write_bytes(b"not-a-namespace-link")
        self.check_mounts_clear(False)

    def test_mounts_clear_rejects_target_bind_in_either_mount_view(self):
        proc = self.prepare_mount_views()
        for view in (proc / "mounts", proc / "1/mounts"):
            original = view.read_text()
            for target in ("/system/bin/netd", "/system/etc/install-recovery.sh"):
                with self.subTest(view=view, target=target):
                    view.write_text(original + "tmpfs " + target + " tmpfs ro 0 0\n", encoding="ascii")
                    self.check_mounts_clear(False)
            view.write_text(original, encoding="ascii")

    def test_mounts_clear_rejects_target_hash_mismatch_in_either_file(self):
        proc = self.prepare_mount_views()
        for path in ("system/bin/netd", "system/etc/install-recovery.sh"):
            with self.subTest(path=path):
                target = proc / "1/root" / path
                original = target.read_bytes()
                target.write_bytes(b"foreign-object")
                self.check_mounts_clear(False)
                target.write_bytes(original)

    def test_mounts_clear_rejects_unknown_mountinfo_even_with_equal_namespace(self):
        proc = self.prepare_mount_views(namespace="same")
        (proc / "1/mountinfo").unlink()
        self.check_mounts_clear(False)

    def test_system_write_gate_rejects_readonly_before_creating_stage(self):
        proc = self.prepare_mount_views()
        target = proc / "self/root/system/bin/netd"
        original = target.read_bytes()
        expected = hashlib.sha256(self.file.read_bytes()).hexdigest()
        result = self.shell('write_mount=21:1:179:5:/:/system\n'
                            'atomic_put "$TEST_FILE" "$NETD" ' + expected + ' 755 0:0', proc_fixture=True)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(target.read_bytes(), original)
        self.assertEqual(list(target.parent.glob("netd.stockapp-*")), [])

    def test_system_write_gate_rechecks_identity_before_rename(self):
        proc = self.prepare_mount_views()
        target = proc / "self/root/system/bin/netd"
        original = target.read_bytes()
        expected = hashlib.sha256(self.file.read_bytes()).hexdigest()
        for view in ("self", "1"):
            (proc / view / "mountinfo").write_text(OTHER + SYSTEM_RW + "\n", encoding="ascii")
        # Only the OS sync boundary is adapted: simulate both proc records
        # switching to another /system mount object after staging, before mv.
        change = "sync() { command sed -i 's/^21 1 /22 1 /' " + " ".join(
            shlex.quote(str(proc / view / "mountinfo")) for view in ("self", "1")) + "; }\n"
        result = self.shell(change + 'write_mount=21:1:179:5:/:/system\n'
                            'atomic_put "$TEST_FILE" "$NETD" ' + expected + ' 755 0:0', proc_fixture=True)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(target.read_bytes(), original)
        staged = list(target.parent.glob("netd.stockapp-*"))
        self.assertEqual(len(staged), 1, "Gate should reject after staging and before rename")
        self.assertEqual(staged[0].read_bytes(), self.file.read_bytes())

    def test_rw_transitions_verified_ro_to_rw(self):
        proc = self.prepare_mount_views()
        result = self.shell('rw && "$BB" printf "%s\\n" "$system_touched|$write_mount"',
                            proc_fixture=True, mount_effect="rw")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "1|21:1:179:5:/:/system")
        self.assertEqual((self.root / "remounts").read_text().splitlines(), ["mount -o remount,rw /system"])
        for view in ("self", "1"):
            self.assertEqual((proc / view / "mountinfo").read_text(), OTHER + SYSTEM_RW + "\n")

    def test_rw_reenters_owned_same_rw_object_without_remount(self):
        proc = self.prepare_mount_views()
        for view in ("self", "1"):
            (proc / view / "mountinfo").write_text(OTHER + SYSTEM_RW + "\n", encoding="ascii")
        result = self.shell('system_touched=1; write_mount=21:1:179:5:/:/system; rw',
                            proc_fixture=True, mount_effect="fail")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.root / "remounts").exists())

    def test_rw_rejects_nonowned_rw_or_missing_owned_identity(self):
        proc = self.prepare_mount_views()
        for view in ("self", "1"):
            (proc / view / "mountinfo").write_text(OTHER + SYSTEM_RW + "\n", encoding="ascii")
        for state in ("system_touched=0; write_mount=21:1:179:5:/:/system", "system_touched=1; write_mount="):
            with self.subTest(state=state):
                result = self.shell(state + "; rw", proc_fixture=True, mount_effect="rw")
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertFalse((self.root / "remounts").exists())

    def test_rw_rejects_changed_owned_key_or_mixed_views(self):
        proc = self.prepare_mount_views()
        cases = ((SYSTEM_RW.replace("21 1 ", "22 1 "), SYSTEM_RW.replace("21 1 ", "22 1 ")),
                 (SYSTEM_RO.replace("21 1 ", "22 1 "), SYSTEM_RO.replace("21 1 ", "22 1 ")),
                 (SYSTEM_RW, SYSTEM_RO))
        for ours, init in cases:
            with self.subTest(ours=ours, init=init):
                (proc / "self/mountinfo").write_text(OTHER + ours + "\n", encoding="ascii")
                (proc / "1/mountinfo").write_text(OTHER + init + "\n", encoding="ascii")
                result = self.shell('system_touched=1; write_mount=21:1:179:5:/:/system; rw',
                                    proc_fixture=True, mount_effect="rw")
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertFalse((self.root / "remounts").exists())

    def test_rw_remount_failure_exits_with_recovery_ownership_preserved(self):
        proc = self.prepare_mount_views()
        result = self.shell('rw; rc=$?; "$BB" printf "%s\\n" "$system_touched|$write_mount"; exit "$rc"',
                            proc_fixture=True, mount_effect="fail")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(result.stdout.strip(), "1|21:1:179:5:/:/system")
        self.assertEqual((self.root / "remounts").read_text().splitlines(), ["mount -o remount,rw /system"])
        for view in ("self", "1"):
            self.assertEqual((proc / view / "mountinfo").read_text(), OTHER + SYSTEM_RO + "\n")


if __name__ == "__main__":
    unittest.main()
