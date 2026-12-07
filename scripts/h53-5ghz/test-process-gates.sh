#!/usr/bin/env bash
# Process-enumeration / stale-clear gate witnesses against the ACTUAL csa-ctl.sh functions.
# Mirrors the independent review's methodology (extract the real function prefix, run it under a real POSIX
# shell, stub ONLY the process table) but asserts the FIXED behavior. HOST analogue only: the ps table and
# /proc stat are stubs; no radio, no device, no API18/RF claim.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/csa-ctl.sh"
T="$(mktemp -d "${TMPDIR:-/tmp}/csagate.XXXXXX")"
trap 'rm -rf "$T"' EXIT
awk 'index($0,"# =========================== _run"){exit} {print}' "$SRC" > "$T/funcs.sh"
printf '#!/bin/sh\nc="$1"; shift; exec "$c" "$@"\n' > "$T/bb"; chmod +x "$T/bb"   # busybox->host awk shim

PASS=0; FAILN=0
chk(){ if eval "$2"; then echo "   PASS: $1"; PASS=$((PASS+1)); else echo "   **FAIL**: $1 [$2]"; FAILN=$((FAILN+1)); fi; }
mkproc(){ mkdir -p "$T/proc/$1"; printf '%s\n' "$2" > "$T/proc/$1/stat"; }
reset_proc(){ rm -rf "$T/proc"; mkdir -p "$T/proc"; }
# write a ps-table file the run_to override will cat for `ps`
setps(){ printf '%s\n' "$@" > "$T/pstable"; }
runcase(){ env PATH="/usr/bin:/bin" /bin/sh "$T/case.sh" >"$T/out" 2>"$T/err"; }

# common header for each case.sh: source real funcs, point BB/PROC at stubs, override run_to so that a
# `... ps` invocation prints the stub table with rc0, and a timeout case returns 137 with no output.
hdr() {
  cat > "$T/case.sh" <<EOF
. "$T/funcs.sh"
H53_BB="$T/bb"; H53_PROC="$T/proc"
EOF
}

echo "===== process-gate witnesses (fixed source sha256=$(shasum -a256 "$SRC" | awk '{print $1}')) ====="

echo "--- G1: ps TIMEOUT (run_to rc137, no output) -> enumeration UNKNOWN -> stale clear REFUSED ---"
reset_proc; hdr
cat >> "$T/case.sh" <<EOF
run_to() { return 137; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
echo "ps_rc=\$PS_RC live=\$(hostapd_live && echo y || echo n)"
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G1 stale clear REFUSED on ps timeout" "grep -q REFUSED '$T/out'"
chk "G1 hostapd_live=n on unknown enumeration (fail-safe)" "grep -q 'live=n' '$T/out'"

echo "--- G2: first zombie (netd child) + SECOND live hostapd -> REFUSED; enumerate ALL candidates ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 12 '12 (hostapd) S 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '12 root /system/bin/hostapd' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
echo "live=\$(hostapd_live && echo y || echo n)"
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G2 stale clear REFUSED (second hostapd is live)" "grep -q REFUSED '$T/out'"
chk "G2 hostapd_live=y (enumerates ALL candidates, not just first)" "grep -q 'live=y' '$T/out'"

echo "--- G3: hostapd pid present but /proc stat MISSING -> UNKNOWN -> REFUSED ---"
reset_proc; mkproc 22 '22 (netd) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G3 stale clear REFUSED (candidate stat unreadable/unknown)" "grep -q REFUSED '$T/out'"

echo "--- G4: ONLY a netd-owned zombie, no live owner -> WARRANTED (the known real-recovery case) ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
echo "live=\$(hostapd_live && echo y || echo n)"
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G4 stale clear WARRANTED (netd-owned zombie, no live owner)" "grep -q APPROVED '$T/out'"
chk "G4 hostapd_live=n" "grep -q 'live=n' '$T/out'"

echo "--- G5: ps OK but NO hostapd line -> no proven zombie -> REFUSED (absence is not clearable) ---"
reset_proc; mkproc 22 '22 (netd) S 1 0 0'
setps 'PID USER COMMAND' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G5 stale clear REFUSED (no proven netd-owned zombie)" "grep -q REFUSED '$T/out'"

echo "--- G6 (P2-1): zombie's PPID matches a ps 'netd' line whose /proc comm is NOT netd -> REFUSED ---"
# ps labels pid 22 as netd, but /proc/22/stat identity is (unrelated): ownership NOT proven.
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (unrelated) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G6 stale clear REFUSED (netd identity mismatch)" "grep -q REFUSED '$T/out'"

echo "--- G7 (P2-1): zombie's PPID matches a ps 'netd' line whose /proc stat is MISSING -> REFUSED ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'   # no /proc/22/stat
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '22 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G7 stale clear REFUSED (netd stat missing/unknown)" "grep -q REFUSED '$T/out'"

echo "--- G8 (P2-1): TWO 'netd' ps matches -> ambiguous netd identity -> REFUSED ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'; mkproc 23 '23 (netd) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd' '22 root /system/bin/netd' '23 root /system/bin/netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G8 stale clear REFUSED (ambiguous netd)" "grep -q REFUSED '$T/out'"

echo "--- G9: actual H53 timeout/hostapd_cli command pattern is not a daemon candidate ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'; mkproc 8477 '8477 (busybox) S 1 0 0'
setps 'PID USER COMMAND' '11 root /system/bin/hostapd -e /data/misc/wifi/entropy.bin /data/misc/wifi/hostapd.conf' '22 root /system/bin/netd' '8477 root /system/bin/busybox timeout -t 6 -s 9 /system/bin/hostapd_cli -p /data/misc/wifi/hostapd -i wlan0 status' '8478 root /system/bin/busybox grep hostapd' '8479 root /system/bin/busybox timeout -t 6 -s 9 /system/bin/hostapd' '8480 root /system/bin/busybox grep netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
scan_ps; echo "daemon_pids=\$(hostapd_pids)"
case "\$(hostapd_pids)" in 11) echo EXACT_DAEMON ;; *) echo EXTRA_CANDIDATE ;; esac
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase; sed 's/^/   | /' "$T/out"
chk "G9 only the actual hostapd is a candidate" "grep -q '^EXACT_DAEMON$' '$T/out'"
chk "G9 known zombie recovery is not blocked by hostapd_cli timeout monitor" "grep -q APPROVED '$T/out'"

echo "--- G10: daemon spellings, CLI names and similarly named tools remain distinct ---"
for daemon in hostapd '[hostapd]' /system/bin/hostapd; do
  reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'
  setps 'PID USER COMMAND' "11 root $daemon" '22 root /system/bin/netd' '33 root /system/bin/hostapd_cli status' '34 root netd-helper' '35 root /system/bin/hostapd-debug'
  hdr
  cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
scan_ps; echo "daemon_pids=\$(hostapd_pids) netd=\$(verified_netd_pid)"
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
  runcase; sed 's/^/   | /' "$T/out"
  chk "G10 exact daemon spelling $daemon and verified parent" "grep -q '^daemon_pids=11 netd=22$' '$T/out' && grep -q APPROVED '$T/out'"
done

echo "--- G11: host fixture USER/PID/PPID/NAME column order remains supported ---"
reset_proc; mkproc 11 '11 (hostapd) Z 22 0 0'; mkproc 22 '22 (netd) S 1 0 0'
setps 'USER PID PPID NAME' 'wifi 11 22 hostapd' 'root 22 1 netd' 'root 33 1 /system/bin/busybox grep hostapd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
EOF
runcase
chk "G11 valid fixture daemon identities still warrant recovery" "grep -q APPROVED '$T/out'"

echo "--- G12: unknown command header refuses health and stale cleanup ---"
setps 'PID USER UNKNOWN' '11 root hostapd' '22 root netd'
hdr
cat >> "$T/case.sh" <<EOF
run_to() { shift; case "\$*" in *ps*) cat "$T/pstable";; esac; return 0; }
if stale_clear_warranted >/dev/null 2>&1; then echo APPROVED; else echo REFUSED; fi
echo "live=\$(hostapd_live && echo y || echo n)"
EOF
runcase
chk "G12 unknown column format refuses" "grep -q REFUSED '$T/out' && grep -q 'live=n' '$T/out'"

echo "=================================================="
echo "process-gate RESULT: PASS=$PASS FAIL=$FAILN"
[ "$FAILN" -eq 0 ]
