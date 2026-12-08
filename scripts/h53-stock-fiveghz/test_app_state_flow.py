"""Shipping-function recovery state regressions on real temporary files.

Linux/WSL root is required for real uid/mode/link/rename/lock semantics. Android-only
mounts, getprop, process-image lookup and reboot are explicit OS adapters below; these
tests do not claim a successful Android boot, RF, CarPlay or real power interruption.
"""
import hashlib
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
ASSETS = REPO / "shared/src/main/assets/geely-stock-hotspot"
SOURCE = (ASSETS / "maintenance.sh").read_text(encoding="utf-8")
# Load the real definitions, never its device main. Only the external reboot is redirected.
LIBRARY = SOURCE.split("\ntarget || exit 2", 1)[0].replace("/system/bin/reboot", "record_reboot")
BOOT = "01234567-89ab-cdef-0123-456789abcdef"
OLD_BOOT = "11234567-89ab-cdef-0123-456789abcdef"
NONCE = "0123456789abcdef0123456789abcdef"


@unittest.skipUnless(os.name == "posix" and hasattr(os, "geteuid") and os.geteuid() == 0,
                     "Run under Linux/WSL root; not an Android boot emulator")
class AppStateFlow(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="h53-stockapp-state-")
        self.root = Path(self.temp.name).resolve()
        self.assertTrue(self.root.name.startswith("h53-stockapp-state-"))
        self.state = self.root / "state"
        self.private = self.root / "private"
        self.sysbin = self.root / "system-bin"
        self.sysetc = self.root / "system-etc"
        for directory in (self.state, self.private, self.sysbin, self.sysetc):
            directory.mkdir(mode=0o700)
        self.original = b"known-original-image"
        self.candidate = b"known-candidate-image"
        self.hook = b"original-hook"
        self.sha = lambda data: hashlib.sha256(data).hexdigest()
        self.orig_sha = self.sha(self.original)
        self.cand_sha = self.sha(self.candidate)
        self.hook_sha = self.sha(self.hook)
        self.netd = self.root / "netd"
        self.live_hook = self.root / "hook"
        self.runtime = self.root / "running-image"
        self.put(self.netd, self.candidate)
        self.put(self.runtime, self.candidate)
        for name in ("maintenance.sh", "legacy-shim.sh", "hook-wrapper.sh"):
            data = (ASSETS / name).read_bytes()
            self.put(self.private / name, data)
        self.put(self.live_hook, (ASSETS / "hook-wrapper.sh").read_bytes())
        self.put(self.state / "netd.original", self.original)
        self.put(self.state / "hook.original", self.hook)
        self.put(self.state / "maintenance.sh", (ASSETS / "maintenance.sh").read_bytes())
        self.put(self.state / "persistent-install.sh", (ASSETS / "legacy-shim.sh").read_bytes())
        self.put(self.state / "hook.wrapped", (ASSETS / "hook-wrapper.sh").read_bytes())
        self.put(self.state / "script.sha256", self.sha((ASSETS / "maintenance.sh").read_bytes()) + "\n")
        for name, value in {"install-boot": OLD_BOOT, "manual-boot": OLD_BOOT, "accepted-boot": "none",
                            "target": self.orig_sha, "phase": "manual-restored"}.items():
            self.put(self.state / name, value + "\n")
        self.put(self.private / ("original-" + NONCE + ".bin"), self.original)
        self.put(self.private / ("target-" + NONCE + ".bin"), self.candidate)

    def tearDown(self):
        self.temp.cleanup()

    @staticmethod
    def put(path, data):
        path.write_bytes(data.encode() if isinstance(data, str) else data)
        path.chmod(0o600)

    def shell(self, command):
        variables = {
            "ROOT": self.root, "D": self.state, "PRIVATE": self.private, "NETD": self.netd,
            "HOOKFILE": self.live_hook, "RUNTIME": self.runtime, "LOCK": self.root / "lock",
            "SYSBIN": self.sysbin, "SYSETC": self.sysetc, "ORIG": self.orig_sha, "CAND": self.cand_sha,
            "HOOK": self.hook_sha, "boot": BOOT, "nonce": NONCE,
            "payload_hash": self.sha((ASSETS / "maintenance.sh").read_bytes()),
            "script_hash": self.sha((ASSETS / "maintenance.sh").read_bytes()),
            "payload_shim": self.sha((ASSETS / "legacy-shim.sh").read_bytes()),
            "shim_hash": self.sha((ASSETS / "legacy-shim.sh").read_bytes()),
            "wrapper_hash": self.sha((ASSETS / "hook-wrapper.sh").read_bytes()),
        }
        setup = "\n".join(k + "=" + shlex.quote(str(v)) for k, v in variables.items())
        adapters = r'''
BB=host_bb
host_bb() {
    case "$1" in
        pidof) echo 777 ;;
        df)
            if [ -e "$ROOT/df-wrapped" ]; then
                printf 'Filesystem 1024-blocks Used Available Capacity Mounted\n/dev/long-device-name\n999999 1 999998 1%% /host\n'
            else
                printf 'Filesystem 1024-blocks Used Available Capacity Mounted\nhost 999999 1 999998 1%% /host\n'
            fi ;;
        find)
            shift
            case "$1" in /system/bin) shift; command find "$SYSBIN" "$@" ;;
                /system/etc) shift; command find "$SYSETC" "$@" ;;
                *) command find "$@" ;;
            esac ;;
        *) command "$@" ;;
    esac
}
hash() {
    case "$1" in
        /proc/777/exe) sha256sum "$RUNTIME" ;;
        /proc/1/root/system/bin/netd) sha256sum "$NETD" ;;
        /proc/1/root/system/etc/install-recovery.sh) sha256sum "$HOOKFILE" ;;
        *) sha256sum "$1" ;;
    esac | awk '{print $1}'
}
getprop() { case "$1" in init.svc.flash_recovery) echo stopped ;; init.svc.netd) echo running ;; *) return 1 ;; esac; }
mounts_clear() { return 0; }
system_mount_identity() { our_mount=fixture; return 0; }
rw() { echo rw >> "$ROOT/remounts"; system_touched=1; write_mount=fixture::::; touch "$ROOT/writable"; }
ro() { echo ro >> "$ROOT/remounts"; test ! -e "$ROOT/ro-fail" || return 1; rm -f "$ROOT/writable"; system_touched=0; }
system_readonly() { test ! -e "$ROOT/writable"; }
lease_valid() { test ! -e "$ROOT/cancelled"; }
record_reboot() { echo request >> "$ROOT/reboots"; }
'''
        return subprocess.run(["/bin/sh", "-c", LIBRARY + "\n" + setup + "\n" + adapters + "\n" + command],
                              capture_output=True, text=True, timeout=15)

    def test_manual_intent_before_restore_reconciles_candidate_and_reboots_once(self):
        result = self.shell("guard")
        self.assertEqual(result.returncode, 20, result.stderr)
        self.assertEqual(self.netd.read_bytes(), self.original)
        self.assertEqual(self.live_hook.read_bytes(), self.hook)
        self.assertEqual((self.root / "reboots").read_text(), "request\n")
        self.assertFalse((self.root / "lock").exists())

    def test_same_manual_intent_with_original_running_needs_no_reboot(self):
        self.put(self.netd, self.original)
        self.put(self.runtime, self.original)
        result = self.shell("guard")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.live_hook.read_bytes(), self.hook)
        self.assertFalse((self.root / "reboots").exists())

    def test_original_and_original_hook_orphan_only_repairs_metadata(self):
        self.put(self.netd, self.original)
        self.put(self.runtime, self.original)
        self.put(self.live_hook, self.hook)
        self.put(self.state / "phase", "armed\n")
        result = self.shell("manual_restore")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.state / "phase").read_text(), "manual-restored\n")
        self.assertFalse((self.root / "remounts").exists())
        self.assertFalse((self.root / "reboots").exists())

    def test_original_with_wrapped_hook_reconciles_instead_of_hash_only_early_return(self):
        self.put(self.netd, self.original)
        self.put(self.runtime, self.original)
        self.put(self.state / "phase", "preparing\n")
        result = self.shell("manual_restore")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.live_hook.read_bytes(), self.hook)
        self.assertEqual((self.state / "phase").read_text(), "manual-restored\n")
        self.assertFalse((self.root / "reboots").exists())

    def test_restore_then_enable_again_uses_real_file_state(self):
        self.put(self.state / "phase", "committed\n")
        first = self.shell("manual_restore")
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(self.netd.read_bytes(), self.original)
        self.put(self.runtime, self.original)
        second = self.shell('install "$CAND"')
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual(self.netd.read_bytes(), self.candidate)
        self.assertEqual((self.state / "phase").read_text(), "awaiting-boot\n")
        self.assertEqual((self.state / "accepted-boot").read_text(), "none\n")
        self.assertEqual(self.live_hook.read_bytes(), (ASSETS / "hook-wrapper.sh").read_bytes())

    def test_missing_legacy_new_manifest_does_not_invent_reboot_capability(self):
        (self.state / "maintenance.sh").unlink()
        (self.state / "script.sha256").unlink()
        self.put(self.state / "phase", "committed\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.live_hook, self.hook)
        result = self.shell("reboot_ready")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / "reboots").exists())

    def test_verified_pending_boot_has_reboot_capability(self):
        self.put(self.state / "phase", "awaiting-boot\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.state / "install-boot", BOOT + "\n")
        result = self.shell("reboot_ready")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.root / "reboots").exists())

    def test_idle_committed_image_does_not_offer_redundant_reboot(self):
        self.put(self.state / "phase", "committed\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.live_hook, self.hook)
        result = self.shell("reboot_ready")
        self.assertNotEqual(result.returncode, 0)

    def test_cleanup_pending_can_reboot_without_rewriting_netd(self):
        self.put(self.state / "phase", "committed\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.assertEqual(self.shell("reboot_ready").returncode, 0)
        self.assertEqual(self.netd.read_bytes(), self.candidate)

    def test_foreign_lock_blocks_reboot_and_is_preserved(self):
        lock = self.root / "lock"
        lock.mkdir(mode=0o700)
        self.put(lock / "owner", "foreign\n")
        self.put(self.state / "phase", "awaiting-boot\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.state / "install-boot", BOOT + "\n")
        self.assertNotEqual(self.shell("reboot_ready").returncode, 0)
        self.assertEqual((lock / "owner").read_text(), "foreign\n")

    def test_already_configured_valid_terminal_does_not_write_or_reboot(self):
        self.put(self.state / "phase", "committed\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.live_hook, self.hook)
        result = self.shell('install "$CAND"')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.root / "remounts").exists())
        self.assertFalse((self.root / "reboots").exists())

    def test_space_parser_accepts_wrapped_busybox_filesystem_column(self):
        self.assertEqual(self.shell("space_available").returncode, 0)
        self.put(self.root / "df-wrapped", b"yes")
        self.assertEqual(self.shell("space_available").returncode, 0)

    def test_reboot_dispatch_emits_request_marker_before_external_reboot(self):
        self.put(self.state / "phase", "awaiting-boot\n")
        self.put(self.state / "target", self.cand_sha + "\n")
        self.put(self.state / "install-boot", BOOT + "\n")
        # Execute the shipping action body, with only the external reboot redirected.
        body = SOURCE.split("\n    reboot)\n", 1)[1].split(";;", 1)[0]
        result = self.shell(body.replace("/system/bin/reboot", "record_reboot"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("H53_STOCK5G_REBOOT_REQUESTED", result.stdout)
        self.assertEqual((self.root / "reboots").read_text(), "request\n")


if __name__ == "__main__":
    unittest.main()
