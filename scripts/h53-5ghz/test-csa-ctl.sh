#!/usr/bin/env bash
# Offline control-logic test for csa-ctl.sh (the single detached controller).
#
# SCOPE / HONESTY: exercises the REAL csa-ctl.sh source (unmodified) by pointing its env-overridable tool
# paths at stub binaries that MODEL radio/process/framework STATE. The per-command timeout path uses a
# busybox-shim whose `timeout` applet is a REAL bounded Python subprocess (a host analogue of
# `busybox timeout -t N -s 9`, not proof of the target implementation). It validates: control flow, foreground-timeout signal safety (via Windows'
# own real-process repro), cross-instance lock, deadline/clock handling, exit codes, baseline-refuse,
# strict hostapd_live, and the netd-owned-zombie recovery gate.
# It does NOT model Broadcom firmware, bcmdhd, nl80211, iPhone, CarPlay, or API18 behavior. A PASS means
# the CONTROL LOGIC is correct given modeled tool outputs; it is NOT evidence that 5GHz works on the car.
# The hostapd pid/stat and radio are modeled; real process/signal/deadline behavior uses the actual OS.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/csa-ctl.sh"
T="$(mktemp -d "${TMPDIR:-/tmp}/csactl.XXXXXX")"
TRACES="$HERE/_traces"; rm -rf "$TRACES"; mkdir -p "$TRACES"
mkdir -p "$T/bin" "$T/run" "$T/proc" "$T/sys/class/net/wlan0"
STATE="$T/state"; FAIL="$T/failmode"
echo "up" > "$T/sys/class/net/wlan0/operstate"
PASS=0; FAILN=0
chk(){ if eval "$2"; then echo "   PASS: $1"; PASS=$((PASS+1)); else echo "   **FAIL**: $1 [$2]"; FAILN=$((FAILN+1)); fi; }

set_state(){ printf 'realchan=%s\nhcfreq=%s\nfw=%s\nhappid=%s\nhapstate=%s\nhapstat=%s\nppid=%s\n' "$1" "$2" "$3" "$4" "$5" "${6:-ok}" "${7:-1}" > "$STATE"; syncp; }
syncp(){
  rm -rf "$T/proc"/[0-9]* 2>/dev/null
  p=$(grep '^happid=' "$STATE"|cut -d= -f2); s=$(grep '^hapstate=' "$STATE"|cut -d= -f2)
  mode=$(grep '^hapstat=' "$STATE"|cut -d= -f2); pp=$(grep '^ppid=' "$STATE"|cut -d= -f2)
  [ -n "$p" ] || return 0
  mkdir -p "$T/proc/$p"
  case "$mode" in
    missing) : ;;                                   # no stat file (unreadable)
    empty) : > "$T/proc/$p/stat" ;;                 # empty stat
    notident) echo "$p (other) ${s:-R} ${pp:-1} 1 0" > "$T/proc/$p/stat" ;;  # comm != hostapd
    *) echo "$p (hostapd) ${s:-R} ${pp:-1} 1 0" > "$T/proc/$p/stat" ;;
  esac
}
# netd pid fixed at 2323 in the model
mkdir -p "$T/proc/2323"; echo "2323 (netd) S 1 1 0" > "$T/proc/2323/stat"

# ---- real bounded timeout helper used by the busybox-shim ----
cat > "$T/bin/bbtmo.py" <<'EOF'
import sys, subprocess
n=int(sys.argv[1]); cmd=sys.argv[3:]
try:
    r=subprocess.run(cmd, timeout=n)
    sys.exit(r.returncode)
except subprocess.TimeoutExpired:
    sys.exit(137)
EOF

# ---- busybox shim: dispatch applets; `timeout` is a REAL bounded subprocess ----
cat > "$T/bin/busybox" <<EOF
#!/usr/bin/env bash
c="\$1"; shift
case "\$c" in
  awk) exec awk "\$@";; grep) exec grep "\$@";;
  mkdir)
    # Test-only barrier: both controllers reach the lock attempt before REAL mkdir chooses a winner.
    if [ -n "\${H53_LOCK_BARRIER:-}" ] && [ "\$#" = 1 ] && [ "\$1" = "$T/run/geely-csa.lock" ]; then
      : > "\$H53_LOCK_BARRIER/attempt-\$\$"
      for i in \$(seq 1 500); do [ -f "\$H53_LOCK_BARRIER/go" ] && break; /bin/sleep 0.01; done
      [ -f "\$H53_LOCK_BARRIER/go" ] || { : > "\$H53_LOCK_BARRIER/FAILED-\$\$"; exit 124; }
      : > "\$H53_LOCK_BARRIER/passed-\$\$"
    fi
    exec mkdir "\$@";;
  cut) exec cut "\$@";; sha256sum) exec shasum -a 256 "\$@";; sleep) exec "$T/bin/sleep" "\$@";;
  ps)
    p=\$(grep '^happid=' "$STATE" 2>/dev/null|cut -d= -f2)
    echo "USER PID PPID NAME"
    echo "root 2323 1 /system/bin/netd"
    [ -n "\$p" ] && { pp=\$(grep '^ppid=' "$STATE"|cut -d= -f2); echo "root \$p \${pp:-1} /system/bin/hostapd"; };;
  timeout)
    N=10; while [ "\${1:-}" = "-t" ] || [ "\${1:-}" = "-s" ]; do [ "\$1" = "-t" ] && N="\$2"; shift 2; done
    exec python3 -I "$T/bin/bbtmo.py" "\$N" x "\$@";;
  *) echo "busybox: unknown applet \$c" >&2; exit 1;;
esac
EOF

cat > "$T/bin/sleep" <<EOF
#!/usr/bin/env bash
n="\${1:-0}"; n="\${n%%.*}"; [ -n "\$n" ] || n=0   # integer seconds only (advance virtual uptime)
u=\$(cut -d. -f1 "$T/proc/uptime" 2>/dev/null); [ -n "\$u" ] || u=1000
echo "\$((u + n)).00" > "$T/proc/uptime"
exec /bin/sleep 0.01   # tiny REAL wait by absolute path (no recursion into this stub)
EOF

cat > "$T/bin/wl" <<EOF
#!/usr/bin/env bash
STATE="$STATE"; FAIL="$FAIL"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
sv(){ grep -v "^\$1=" "\$STATE" > "\$STATE.t"; echo "\$1=\$2" >> "\$STATE.t"; mv "\$STATE.t" "\$STATE"; }
cs2chan(){ case "\$1" in 2g1) echo 1;; 2g6) echo 6;; 5g149/20) echo 149;; *) echo "";; esac; }
[ "\$1" = "-i" ] && shift 2
sub="\$1"; shift
fm=\$(cat "\$FAIL" 2>/dev/null)
case "\$sub" in
  channel) echo "current mac channel \$(gv realchan)";;
  chanspec) rc=\$(gv realchan); case "\$rc" in 1) echo "2g1 (0x1001)";; 6) echo "6 (0x1006)";; 149) echo "5g149/20 (0xd095)";; *) echo "\$rc";; esac;;
  csa)
    [ -z "\${1:-}" ] && { echo "usage: wl csa <mode> <count> <chanspec>"; exit 0; }
    cs="\$3"; ch=\$(cs2chan "\$cs")
    case "\$fm" in
      csa_nonzero_noerr) exit 1;;
      csa_unsupported_text) echo "CSA is not supported"; exit 0;;
      csa_hang) exec /bin/sleep 999;;
      slow1) [ "\$ch" = "1" ] && command sleep 3; sv realchan "\$ch"; echo ok;;
      slow_real) /bin/sleep 1; sv realchan "\$ch"; echo ok;;
      revert_fail) [ "\$ch" = "6" ] && { echo "revert refused"; exit 1; } || { sv realchan "\$ch"; echo ok; };;
      stuck5g) [ "\$ch" = "6" ] && { echo "refused"; exit 1; } || { sv realchan "\$ch"; echo ok; };;
      *) sv realchan "\$ch"; echo "ok csa->\$cs";;
    esac;;
  *) echo "wl: unknown \$sub"; exit 1;;
esac
EOF

cat > "$T/bin/hostapd_cli" <<EOF
#!/usr/bin/env bash
STATE="$STATE"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
while [ "\${1:-}" = "-i" ] || [ "\${1:-}" = "-p" ]; do shift 2; done
case "\${1:-}" in status) echo "freq=\$(gv hcfreq)";; ping) [ -n "\$(gv happid)" ] && [ "\$(gv hapstate)" != "Z" ] && echo PONG;; esac
EOF

cat > "$T/bin/service" <<EOF
#!/usr/bin/env bash
STATE="$STATE"; T="$T"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
sv(){ grep -v "^\$1=" "\$STATE" > "\$STATE.t"; echo "\$1=\$2" >> "\$STATE.t"; mv "\$STATE.t" "\$STATE"; }
syncp(){ rm -rf "\$T/proc"/[0-9]* 2>/dev/null; p=\$(gv happid); [ -n "\$p" ] && { mkdir -p "\$T/proc/\$p"; echo "\$p (hostapd) \$(gv hapstate) \$(gv ppid) 1 0" > "\$T/proc/\$p/stat"; }; mkdir -p "\$T/proc/2323"; echo "2323 (netd) S 1 1 0" > "\$T/proc/2323/stat"; }
txn="\$3"
if [ "\$txn" = "30" ]; then [ "\$(gv fw)" = "13" ] && echo "Result: Parcel(00000000 0000000d)" || echo "Result: Parcel(00000000 0000000b)"
elif [ "\$txn" = "29" ]; then en="\${7:-}"
  if [ "\$en" = "0" ]; then sv fw 11; sv happid ""; syncp
  else sv fw 13; sv realchan 6; sv hcfreq 2437; sv happid 14152; sv hapstate R; sv hapstat ok; sv ppid 2323; syncp; fi
  echo "Result: Parcel(00000000)"; fi
EOF

cat > "$T/bin/ndc" <<EOF
#!/usr/bin/env bash
STATE="$STATE"; T="$T"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
sv(){ grep -v "^\$1=" "\$STATE" > "\$STATE.t"; echo "\$1=\$2" >> "\$STATE.t"; mv "\$STATE.t" "\$STATE"; }
if [ "\$2" = "startap" ]; then sv happid 15999; sv hapstate R; sv hapstat ok; sv ppid 2323; sv realchan 6; sv fw 13; sv hcfreq 2437
  rm -rf "\$T/proc"/[0-9]* 2>/dev/null; mkdir -p "\$T/proc/15999"; echo "15999 (hostapd) R 2323 1 0" > "\$T/proc/15999/stat"; mkdir -p "\$T/proc/2323"; echo "2323 (netd) S 1 1 0" > "\$T/proc/2323/stat"; fi
echo "214 0 Ok"
EOF

chmod +x "$T/bin/"*

# env that points the REAL source at the stubs
ENVV=(PATH="$T/bin:$PATH" H53_BB="$T/bin/busybox" H53_SH="/bin/sh" H53_WL="$T/bin/wl"
  H53_HC="$T/bin/hostapd_cli" H53_SVC="$T/bin/service" H53_NDC="$T/bin/ndc" H53_UPTIME="$T/proc/uptime"
  H53_PROC="$T/proc" H53_NETDIR="$T/sys/class/net" H53_RUNROOT="$T/run" H53_SETTLE=2 H53_MIN_SAME=5 H53_MIN_CROSS=5 H53_DWELL=3)
runrun(){ # runrun MODE BUDGET LABEL [SVC_OVERRIDE]
  echo "1000.00" > "$T/proc/uptime"
  local svc="$T/bin/service"; [ -n "${4:-}" ] && svc="$4"
  env "${ENVV[@]}" H53_SVC="$svc" bash "$SRC" _run "$1" "$T/run/$3" "$2" >/dev/null 2>&1
  RC=$?; cp "$T/run/$3/result.txt" "$TRACES/$3.txt" 2>/dev/null; return 0
}
# Never remove a live controller's lock or rewrite its shared fixture after merely seeing a log line.
reset(){
  [ ! -d "$T/run/geely-csa.lock" ] || { echo "FATAL: previous controller lock remains; fixture retained at $T"; exit 1; }
  echo "1000.00" > "$T/proc/uptime"; : > "$FAIL"
}
finish_controller(){
  local rd="$1" pid="" state="" i
  for i in $(seq 1 600); do
    if [ -z "$pid" ]; then pid=$(sed -n 's/.*RUN start .* pid=\([0-9][0-9]*\)$/\1/p' "$rd/result.txt" 2>/dev/null | head -1); fi
    if [ -n "$pid" ]; then
      state=$(ps -p "$pid" -o stat= 2>/dev/null | tr -d ' ')
      case "$state" in
        ''|Z*)
          grep -qE 'RUN RESULT|ABORT' "$rd/result.txt" || { echo "FATAL: controller $pid exited without verdict; fixture retained at $T"; exit 1; }
          echo "controller_pid=$pid exited (state=${state:-absent})" >> "$TRACES/controller-lifecycle.txt"
          return 0;;
      esac
    fi
    /bin/sleep 0.05
  done
  echo "FATAL: controller pid=${pid:-unknown} did not exit; do not reset fixture $T"
  exit 1
}

echo "############ A: happy same -> healthy 6, exit 0 ############"
reset; set_state 6 2437 13 14152 R; runrun same 120 A; echo "exit=$RC"; sed 's/^/ | /' "$TRACES/A.txt"
chk "A exit 0" "[ $RC -eq 0 ]"; chk "A SAME_OK=1" "grep -q 'SAME_OK=1' '$TRACES/A.txt'"
chk "A healthy final 6" "grep -q 'final_real_chan=\[6\] healthy=y' '$TRACES/A.txt'"; echo

echo "############ B (P1-1): real WL 149 but hostapd cache 2437 -> baseline NOT healthy, refuse, no NOOP ############"
reset; set_state 149 2437 13 14152 R; runrun same 120 B; echo "exit=$RC"; grep -E 'HEALTH|ABORT|RECOVER|SWITCH' "$TRACES/B.txt"|sed 's/^/ | /'
chk "B real_chan 149 flagged not healthy" "grep -q 'real_chan=149 != 6' '$TRACES/B.txt'"
chk "B refused (no NOOP pass on cache)" "grep -q 'refusing' '$TRACES/B.txt'"
chk "B issued NO switch and NO recover (P1-5 baseline refuse)" "! grep -qE 'SWITCH->|RECOVER begin' '$TRACES/B.txt'"; echo

echo "############ C (P1-2): C1 to 1 ok but revert->6 fails -> SAME_OK=0, recover via framework, exit !=0path->healthy ############"
reset; set_state 6 2437 13 14152 R; echo revert_fail > "$FAIL"
env "${ENVV[@]}" bash "$SRC" _run same "$T/run/C" 120 >/dev/null 2>&1; RC=$?; cp "$T/run/C/result.txt" "$TRACES/C.txt"
echo "exit=$RC"; grep -E 'SWITCH|SAME_OK|RECOVER|RUN RESULT' "$TRACES/C.txt"|sed 's/^/ | /'
chk "C SAME_OK=0 (revert not verified)" "grep -q 'SAME_OK=0' '$TRACES/C.txt'"
chk "C recovered to healthy" "grep -q 'healthy=y' '$TRACES/C.txt'"
chk "C did not pass on reached-target (SAME_OK still 0)" "grep -q 'SAME_OK=0 REACHED_149=0 CROSS_OK=0' '$TRACES/C.txt'"; echo

echo "############ D (P1-2b): csa nonzero no error text -> switch FAIL ############"
reset; set_state 6 2437 13 14152 R; echo csa_nonzero_noerr > "$FAIL"
env "${ENVV[@]}" bash "$SRC" _run same "$T/run/D" 120 >/dev/null 2>&1; RC=$?; cp "$T/run/D/result.txt" "$TRACES/D.txt"
echo "exit=$RC"; grep -E 'SWITCH|SAME_OK' "$TRACES/D.txt"|sed 's/^/ | /'
chk "D switch to 1 FAIL on nonzero rc" "grep -q 'SWITCH->1 FAIL backend_rc' '$TRACES/D.txt'"
chk "D SAME_OK=0" "grep -q 'SAME_OK=0' '$TRACES/D.txt'"; echo

echo "############ E (timeout): hanging wl csa killed by busybox-timeout(10s) ############"
reset; set_state 6 2437 13 14152 R; echo csa_hang > "$FAIL"; S=$(date +%s)
env "${ENVV[@]}" bash "$SRC" _run same "$T/run/E" 120 >/dev/null 2>&1; RC=$?; E=$(date +%s); cp "$T/run/E/result.txt" "$TRACES/E.txt"
echo "exit=$RC wall=$((E-S))s"; grep -E 'SWITCH' "$TRACES/E.txt"|sed 's/^/ | /'
chk "E switch to 1 FAIL (backend killed)" "grep -q 'SWITCH->1 FAIL' '$TRACES/E.txt'"
chk "E bounded (<40s)" "[ $((E-S)) -lt 40 ]"   # busybox-timeout shim (python subprocess) reaps the hung child; no broad pkill
echo

echo "############ F (P1-3 deadline): after deadline NO further switch ############"
reset; set_state 6 2437 13 14152 R
env "${ENVV[@]}" H53_SETTLE=9 bash "$SRC" _run cross "$T/run/F" 5 3 >/dev/null 2>&1; RC=$?; cp "$T/run/F/result.txt" "$TRACES/F.txt"
echo "exit=$RC"; grep -E 'GUARD|SWITCH|SKIPPED|RUN RESULT' "$TRACES/F.txt"|sed 's/^/ | /'
chk "F guard fires on deadline" "grep -q 'GUARD deadline reached' '$TRACES/F.txt'"
chk "F a switch was SKIPPED after deadline" "grep -q 'SKIPPED (deadline/cancel)' '$TRACES/F.txt'"
chk "F ends healthy 6" "grep -q 'final_real_chan=\[6\] healthy=y' '$TRACES/F.txt'"; echo

echo "############ G (P1-5 clock): unreadable uptime -> fail-safe refuse, no switch ############"
reset; set_state 6 2437 13 14152 R; echo "garbage" > "$T/proc/uptime"
env "${ENVV[@]}" bash "$SRC" _run same "$T/run/G" 120 >/dev/null 2>&1; RC=$?; cp "$T/run/G/result.txt" "$TRACES/G.txt" 2>/dev/null
echo "exit=$RC"; sed 's/^/ | /' "$TRACES/G.txt"
chk "G abort on clock unknown exit 2" "[ $RC -eq 2 ]"; chk "G no SWITCH issued" "! grep -q 'SWITCH->' '$TRACES/G.txt'"; echo

echo "############ H (P1-4): recovery must NOT stop a LIVE running hostapd ############"
# baseline healthy, then stuck5g (can't revert to 6), live running hostapd (state R, ppid netd). Use a
# service stub that answers txn30 truthfully (so baseline is healthy) but makes txn29 a no-op (framework
# recovery ineffective), forcing the stale-gate decision -> must SKIP because hostapd is live.
cat > "$T/bin/svc_noop" <<EOF2
#!/usr/bin/env bash
STATE="$STATE"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
[ "\$3" = "30" ] && { [ "\$(gv fw)" = "13" ] && echo "0000000d" || echo "0000000b"; exit 0; }
echo "Result: Parcel(0)"   # txn29: no-op (framework cannot recover in this scenario)
EOF2
chmod +x "$T/bin/svc_noop"
reset; set_state 6 2437 13 14152 R; echo stuck5g > "$FAIL"
env "${ENVV[@]}" H53_SVC="$T/bin/svc_noop" bash "$SRC" _run cross "$T/run/H" 120 3 >/dev/null 2>&1; RC=$?; cp "$T/run/H/result.txt" "$TRACES/H.txt"
echo "exit=$RC"; grep -E 'RECOVER' "$TRACES/H.txt"|sed 's/^/ | /'
chk "H recovery SKIPPED stale-clear (live running hostapd not stopped)" "grep -q 'skip stale-clear' '$TRACES/H.txt'"
chk "H did not ndc-stop a live AP" "! grep -q 'stale-clear (no live owner' '$TRACES/H.txt'"; echo

echo "############ I (P1-4b): proven zombie (state Z, ppid=netd) -> stale-clear taken ############"
reset; set_state 6 2437 13 14152 R; echo stuck5g > "$FAIL"
# After switch to 149 the AP is off home; make hostapd a zombie owned by netd so recovery must stale-clear.
# Simulate by a service stub that, on off/on, leaves a Z hostapd (use /usr/bin/true to skip framework fix),
# and pre-seed a zombie after the run starts is hard; instead start already-zombie but baseline must be
# healthy -> so we make baseline healthy, then stuck5g moves off, hostapd dies to Z via a custom ndc? Use a
# dedicated service stub that sets Z.
cat > "$T/bin/svc_zombie" <<EOF2
#!/usr/bin/env bash
STATE="$STATE"; T="$T"
gv(){ grep "^\$1=" "\$STATE"|cut -d= -f2; }
sv(){ grep -v "^\$1=" "\$STATE" > "\$STATE.t"; echo "\$1=\$2" >> "\$STATE.t"; mv "\$STATE.t" "\$STATE"; }
txn="\$3"
if [ "\$txn" = "30" ]; then [ "\$(gv fw)" = "13" ] && echo "0000000d" || echo "0000000b"
elif [ "\$txn" = "29" ]; then en="\${7:-}"
  # framework fails to restore; leaves a zombie hostapd owned by netd
  if [ "\$en" = "1" ]; then sv happid 88888; sv hapstate Z; sv hapstat ok; sv ppid 2323; rm -rf "\$T/proc"/[0-9]* 2>/dev/null; mkdir -p "\$T/proc/88888"; echo "88888 (hostapd) Z 2323 1 0" > "\$T/proc/88888/stat"; mkdir -p "\$T/proc/2323"; echo "2323 (netd) S 1 1 0" > "\$T/proc/2323/stat"; fi
  echo "Result: Parcel(0)"; fi
EOF2
chmod +x "$T/bin/svc_zombie"
env "${ENVV[@]}" H53_SVC="$T/bin/svc_zombie" bash "$SRC" _run cross "$T/run/I" 120 3 >/dev/null 2>&1; RC=$?; cp "$T/run/I/result.txt" "$TRACES/I.txt"
echo "exit=$RC"; grep -E 'RECOVER' "$TRACES/I.txt"|sed 's/^/ | /'
chk "I stale-clear WARRANTED for Z+ppid=netd+no-live" "grep -q 'STALE-GATE warranted' '$TRACES/I.txt' && grep -q 'RECOVER stale-clear' '$TRACES/I.txt'"
chk "I recovered healthy after ndc startap" "grep -q 'ok after stale-clear' '$TRACES/I.txt'"; echo

echo "############ J (P1-4c): hostapd pid present but stat MISSING -> not live (baseline refuse) ############"
reset; set_state 6 2437 13 14152 R missing; runrun same 120 J; echo "exit=$RC"; grep -E 'HEALTH|ABORT' "$TRACES/J.txt"|sed 's/^/ | /'
chk "J stat-missing => hostapd not live => not healthy" "grep -q 'hostapd not live' '$TRACES/J.txt'"
chk "J refused, exit 2" "[ $RC -eq 2 ]"; echo

echo "############ K (P1-2): cross budget validation + lock exclusion ############"
reset; set_state 6 2437 13 14152 R
k1=$(env "${ENVV[@]}" bash "$SRC" start cross 0 2>&1); echo "$k1"|grep -qE 'ABORT' && { echo "   PASS: K cross budget 0 rejected ($k1)"; PASS=$((PASS+1)); } || { echo "   **FAIL**: K budget0 [$k1]"; FAILN=$((FAILN+1)); }
k2=$(env "${ENVV[@]}" bash "$SRC" start same 3 2>&1); echo "$k2"|grep -q 'min' && { echo "   PASS: K same below min rejected"; PASS=$((PASS+1)); } || { echo "   **FAIL**: K belowmin"; FAILN=$((FAILN+1)); }
# lock: create a lock dir, then start must refuse
mkdir -p "$T/run/geely-csa.lock"; echo "pid=99999" > "$T/run/geely-csa.lock/owner"
k3=$(env "${ENVV[@]}" bash "$SRC" start same 120 2>&1); echo "$k3"|grep -q 'appears to be running' && { echo "   PASS: K start refuses when lock present (no force-remove)"; PASS=$((PASS+1)); } || { echo "   **FAIL**: K lock"; FAILN=$((FAILN+1)); }
chk "K lock was NOT force-removed" "[ -d '$T/run/geely-csa.lock' ]"; rm -rf "$T/run/geely-csa.lock"; echo

echo "############ L: cross happy path reaches 149, DWELLs, reverts to 6, exit 0 ############"
reset; set_state 6 2437 13 14152 R
env "${ENVV[@]}" bash "$SRC" _run cross "$T/run/L" 120 3 >/dev/null 2>&1; RC=$?; cp "$T/run/L/result.txt" "$TRACES/L.txt"
echo "exit=$RC"; grep -E 'SWITCH->149|DWELL|CROSS_OK|RUN RESULT' "$TRACES/L.txt"|sed 's/^/ | /'
chk "L reached 149" "grep -q 'SWITCH->149 OK' '$TRACES/L.txt'"
chk "L dwelled (full)" "grep -q 'C2 DWELL observed' '$TRACES/L.txt' && grep -q 'full=1' '$TRACES/L.txt'"
chk "L CROSS_OK=1 and healthy 6, exit 0" "grep -q 'CROSS_OK=1' '$TRACES/L.txt' && grep -q 'final_real_chan=\[6\] healthy=y' '$TRACES/L.txt' && [ $RC -eq 0 ]"; echo

echo "############ S (launcher): real detached start via H53_SH=/bin/sh completes and writes a verdict ######"
# Exercises the actual production seam: `start` -> `( \"\$H53_SH\" \"\$SELF\" _run ... & )` detach. Prior
# harness set H53_SH to a two-word string so this path never ran; now H53_SH=/bin/sh.
reset; set_state 6 2437 13 14152 R
sout=$(env "${ENVV[@]}" bash "$SRC" start cross 120 3 2>&1); rd=$(echo "$sout" | sed -n 's/^RESULT_DIR=//p')
echo "   $sout"
finish_controller "$rd"
[ ! -d "$T/run/geely-csa.lock" ] || { echo "FATAL: exited S controller left its lock; retaining $T"; exit 1; }
cp "$rd/result.txt" "$TRACES/S.txt" 2>/dev/null
grep -E 'LOCK acquired|SWITCH->149|CROSS_OK|RUN RESULT' "$TRACES/S.txt"|sed 's/^/ | /'
chk "S detached controller started via launcher and wrote a verdict" "grep -q 'RUN RESULT' '$TRACES/S.txt'"
chk "S launcher path reached 149 then healthy 6" "grep -q 'CROSS_OK=1' '$TRACES/S.txt' && grep -q 'final_real_chan=\[6\] healthy=y' '$TRACES/S.txt'"
echo

echo "############ T (dup start): two simultaneous starts -> exactly ONE writer (authoritative lock) ########"
# Dispatch both launchers concurrently and hold their two lock attempts at a test-only barrier.
# Both must pass start-level prechecks; the real mkdir primitive must select one winner.
reset; set_state 6 2437 13 14152 R; echo slow_real > "$FAIL"
barrier="$T/lock-barrier"; mkdir -p "$barrier"
env "${ENVV[@]}" H53_LOCK_BARRIER="$barrier" bash "$SRC" start same 120 > "$T/start1.txt" 2>&1 & lp1=$!
env "${ENVV[@]}" H53_LOCK_BARRIER="$barrier" bash "$SRC" start same 120 > "$T/start2.txt" 2>&1 & lp2=$!
wait "$lp1"; lrc1=$?; wait "$lp2"; lrc2=$?
s1=$(cat "$T/start1.txt"); rd1=$(echo "$s1"|sed -n 's/^RESULT_DIR=//p')
s2=$(cat "$T/start2.txt"); rd2=$(echo "$s2"|sed -n 's/^RESULT_DIR=//p')
echo "   start1: $s1"; echo "   start2: $s2"
[ "$lrc1" = 0 ] && [ "$lrc2" = 0 ] && [ -n "$rd1" ] && [ -n "$rd2" ] || { echo "FATAL: both launchers must reach controllers; retaining $T"; exit 1; }
attempts=0
for i in $(seq 1 300); do
  attempts=$(find "$barrier" -name 'attempt-*' -type f | wc -l | tr -d ' ')
  [ "$attempts" = 2 ] && break
  /bin/sleep 0.01
done
[ "$attempts" = 2 ] || { echo "FATAL: two lock attempts not observed; retaining $T"; exit 1; }
: > "$barrier/go"
finish_controller "$rd1"; finish_controller "$rd2"
[ ! -d "$T/run/geely-csa.lock" ] || { echo "FATAL: T controller EXIT did not release lock; retaining $T"; exit 1; }
cat "$rd1/result.txt" 2>/dev/null > "$TRACES/T1.txt"; cat "$rd2/result.txt" 2>/dev/null > "$TRACES/T2.txt"
# count writers = result files that acquired the lock AND issued a SWITCH
writers=$(grep -l 'SWITCH->1 backend_rc=' "$TRACES/T1.txt" "$TRACES/T2.txt" 2>/dev/null | wc -l | tr -d ' ')
refused=$(grep -l 'another controller holds the lock' "$TRACES/T1.txt" "$TRACES/T2.txt" 2>/dev/null | wc -l | tr -d ' ')
passed=$(find "$barrier" -name 'passed-*' -type f | wc -l | tr -d ' ')
barrier_failed=$(find "$barrier" -name 'FAILED-*' -type f | wc -l | tr -d ' ')
echo "   attempts=$attempts passed=$passed barrier_failed=$barrier_failed writers(switch-issued)=$writers refused=$refused"; grep -E 'LOCK acquired|another controller|SWITCH->1 ' "$TRACES/T1.txt" "$TRACES/T2.txt" 2>/dev/null | sed 's/^/ | /'
chk "T both controllers reached real mkdir without barrier failure" "[ \"$attempts\" = 2 ] && [ \"$passed\" = 2 ] && [ \"$barrier_failed\" = 0 ]"
chk "T exactly one controller issued a switch" "[ \"$writers\" = 1 ]"
chk "T the other was refused at the controller lock" "[ \"$refused\" = 1 ]"
chk "T winner completed same-band and restored healthy channel6" "grep -q 'SAME_OK=1.*final_real_chan=\[6\] healthy=y' '$TRACES/T1.txt' '$TRACES/T2.txt'"
echo

echo "############ N (portability): head/tr absent (toolbox has neither) -> controller must still work ############"
# Android 4.3 toolbox lacks head and tr (and awk/grep, which the source routes through busybox). Model the
# head/tr gap by shadowing them with failing stubs at the FRONT of PATH; if the source relied on a bare
# head/tr (review finding #1/#2) the run would break. (awk/grep availability is covered by static lint O.)
reset; set_state 6 2437 13 14152 R
mkdir -p "$T/noshim"; printf '#!/bin/sh\necho "head: not found" >&2; exit 127\n' > "$T/noshim/head"; printf '#!/bin/sh\necho "tr: not found" >&2; exit 127\n' > "$T/noshim/tr"; chmod +x "$T/noshim/head" "$T/noshim/tr"
env "${ENVV[@]}" PATH="$T/noshim:$T/bin:$PATH" bash "$SRC" _run same "$T/run/N" 120 >/dev/null 2>&1
RC=$?; cp "$T/run/N/result.txt" "$TRACES/N.txt" 2>/dev/null
echo "exit=$RC"; grep -E 'HEALTH|SWITCH|SAME_OK|RUN RESULT' "$TRACES/N.txt"|sed 's/^/ | /'
chk "N works with head/tr absent (exit 0)" "[ $RC -eq 0 ]"
chk "N SAME_OK=1 healthy (hostapd_live read via busybox awk, not bare head)" "grep -q 'SAME_OK=1' '$TRACES/N.txt' && grep -q 'healthy=y' '$TRACES/N.txt'"
echo

echo "############ O (static lint): no bare head/tr/awk/grep on data paths in csa-ctl.sh ############"
# bare uses of head/tr/awk/grep (not via \$H53_BB / busybox) would break on toolbox. Allow them only when
# immediately preceded by \$H53_BB" or busybox.
# match a bare head/tr/awk/grep in command position (also at end-of-line), excluding busybox-routed uses
# and comment lines. Note: whole-line exclusion is a known limitation (a line mixing a busybox-routed call
# with a separate bare external could be masked); no such line exists and O is a belt-and-suspenders guard
# on top of the runtime N (head/tr absent) test.
bad=$(grep -nE '(^|[^a-zA-Z0-9_"])(head|tr|awk|grep)([[:space:]]|$)' "$SRC" | grep -vE 'H53_BB"? (awk|grep|head|tr|ps|mkdir|sleep|timeout)' | grep -vE '^[0-9]+:[[:space:]]*#' || true)
if [ -z "$bad" ]; then echo "   PASS: O no bare head/tr/awk/grep on data paths"; PASS=$((PASS+1)); else echo "   **FAIL**: O bare externals found:"; echo "$bad"|sed 's/^/      /'; FAILN=$((FAILN+1)); fi
echo

echo "############ P (sub-suite): process-enumeration / stale-clear gate witnesses ############"
if bash "$HERE/test-process-gates.sh" > "$TRACES/P-process-gates.log" 2>&1; then
  echo "   PASS: P process-gate witnesses ($(grep 'process-gate RESULT' "$TRACES/P-process-gates.log"))"; PASS=$((PASS+1))
else
  echo "   **FAIL**: P process-gate witnesses — see $TRACES/P-process-gates.log"; sed 's/^/      /' "$TRACES/P-process-gates.log"; FAILN=$((FAILN+1))
fi
echo

echo "############ U (sub-suite): real-process SIGNAL regression (old race reproduced + new fixed) ############"
if python3 -I "$HERE/test-signal-regression.py" "$SRC" "$TRACES/U-signal.json" > "$TRACES/U-signal.log" 2>&1; then
  echo "   PASS: U signal regression ($(grep 'SIGNAL-REGRESSION' "$TRACES/U-signal.log"))"; PASS=$((PASS+1))
else
  echo "   **FAIL**: U signal regression — see $TRACES/U-signal.log"; tail -20 "$TRACES/U-signal.log"|sed 's/^/      /'; FAILN=$((FAILN+1))
fi
echo

echo "############ W (sub-suite): cancel-during-DWELL -> reached is a fact, trial is NOT passed ############"
if python3 -I "$HERE/test-cancel-dwell.py" "$SRC" "$TRACES/W-cancel.json" > "$TRACES/W-cancel.log" 2>&1; then
  echo "   PASS: W cancel-DWELL ($(grep 'CANCEL-DWELL' "$TRACES/W-cancel.log"))"; PASS=$((PASS+1))
else
  echo "   **FAIL**: W cancel-DWELL — see $TRACES/W-cancel.log"; tail -20 "$TRACES/W-cancel.log"|sed 's/^/      /'; FAILN=$((FAILN+1))
fi
echo

echo "=================================================="
echo "RESULT: PASS=$PASS FAIL=$FAILN   traces in $TRACES/"
echo "(control-logic + real host process/signal/timeout only; NOT firmware/driver/iPhone/vehicle evidence)"
rm -rf "$T"
[ "$FAILN" -eq 0 ]
