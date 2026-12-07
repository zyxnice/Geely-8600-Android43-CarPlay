#!/system/bin/sh
# H53 5GHz CSA controller — the SOLE wireless-command executor.
#
# Design (see docs/H53-5GHZ-CSA-20261207.md and implementation CHECKPOINT §10):
#   * One fully-detached controller process does everything in strict sequence: global-lock -> baseline
#     check -> C1 (same-band 6->1->6 gate) -> (cross, only if C1 passed) C2 (6->149->dwell->6) -> recovery.
#     There is NO second writer / watchdog, so there is no switch-vs-recover race.
#   * The operator only `start`s it (which detaches it) and reads the result file (`status`). The
#     operator issues no wl/hostapd/service/ndc commands.
#   * CROSS-INSTANCE EXCLUSION: a global mkdir-lock is taken before any wireless write; a second start
#     is refused. An unknown/stale lock is reported, NEVER force-removed.
#   * Per-command hard timeout uses the vehicle-verified `busybox timeout -t N -s 9`, run FOREGROUND.
#     This is deliberate: the earlier pure-shell `&`+wait timer let a TERM interrupt `wait` (return 143)
#     while the control child was still alive, so recovery raced a late write. Foreground execution means
#     the next statement only runs after the control child is fully reaped — no concurrent stale writer.
#   * Health oracle is the REAL hardware channel via `wl` (strict {1,6,149}); hostapd_cli cached freq is
#     logged for divergence but is NEVER a success/health criterion. Unknown oracle => NOT healthy.
#   * hostapd "live" requires a readable /proc/<pid>/stat whose comm is (hostapd) and state != Z.
#   * Stale netd cleanup (ndc stop/start) runs ONLY for a proven dead/zombie hostapd owned by netd with
#     no live owner — never on a possibly-live AP.
#   * Monotonic deadline from /proc/uptime; unreadable clock is fail-safe (stop). After the deadline or a
#     TERM/INT, NO further channel switch happens.
#   * If no healthy baseline is established, or this tool has issued NO wireless write, it REFUSES and does
#     NOT run recovery (it must not alter external state it did not touch). Recovery runs only if we wrote.
#   * Backend: Broadcom private `wl csa` (handler 0x2350c, cmd 0x107), independent of nl80211 CHANNEL_SWITCH.
#     Client send-path only is proven; firmware AP acceptance / cross-band / hostapd sync are UNPROVEN ->
#     same-band first, real-oracle gated, failure => recovery.
#   * UNCOVERED boundary: platform SIGKILL/OOM of this controller (no concurrent second recoverer by design).
#
# Writes nothing to /system, /data/misc/wifi/hostapd.conf, country code, or firmware. No reflash.
# Tool/path/iface are env-overridable so offline tests exercise THIS source unmodified against stubs.

: "${H53_BB:=/system/bin/busybox}"
: "${H53_SH:=/system/bin/sh}"
: "${H53_WL:=/system/bin/wl}"
: "${H53_HC:=/system/bin/hostapd_cli}"
: "${H53_SVC:=/system/bin/service}"
: "${H53_NDC:=/system/bin/ndc}"
: "${H53_UPTIME:=/proc/uptime}"
: "${H53_PROC:=/proc}"
: "${H53_NETDIR:=/sys/class/net}"
: "${H53_RUNROOT:=/data/local/tmp}"
: "${H53_IFACE:=wlan0}"
: "${H53_CTRL:=/data/misc/wifi/hostapd}"

CSA_MODE="${H53_CSA_MODE:-1}"
CSA_COUNT="${H53_CSA_COUNT:-3}"
SETTLE="${H53_SETTLE:-4}"
DWELL="${H53_DWELL:-20}"
MIN_SAME="${H53_MIN_SAME:-40}"
MIN_CROSS="${H53_MIN_CROSS:-90}"
LOCKDIR="$H53_RUNROOT/geely-csa.lock"

case "$0" in /*) SELF="$0" ;; *) SELF="$PWD/$0" ;; esac

STOP=0
RECOVERED=0
RECOVER_RC=0
DID_WRITE=0
HELD_LOCK=0
R="/dev/stdout"

now_uptime() {
  # read the raw first field and validate it is numeric; do NOT use awk int() (int("garbage")==0 would
  # mask a corrupt/unreadable clock). Empty/missing/non-numeric -> UNKNOWN (rc1), which callers fail-safe.
  _u=$("$H53_BB" awk '{print $1; exit}' "$H53_UPTIME" 2>/dev/null)
  _u=${_u%%.*}
  case "$_u" in ''|*[!0-9]*) return 1 ;; esac
  echo "$_u"
}
log() { echo "[$(now_uptime 2>/dev/null)] $*" >> "$R" 2>/dev/null; }

# Per-command hard timeout, FOREGROUND, via the vehicle-verified busybox timeout. No backgrounding.
# (Foreground is the fix for the retired pure-shell `&`+wait run_to race, where a TERM interrupting
#  `wait` returned 143 while the control child was still alive and recovery raced a late write.)
run_to() { _to="$1"; shift; "$H53_BB" timeout -t "$_to" -s 9 "$@"; }

# ---------- real hardware oracle ----------
raw_chanspec() { run_to 8 "$H53_WL" -i "$H53_IFACE" chanspec 2>/dev/null; }
hc_freq()      { run_to 8 "$H53_HC" -i "$H53_IFACE" -p "$H53_CTRL" status 2>/dev/null | "$H53_BB" awk -F= '$1=="freq"{print $2}'; }
real_chan() {
  _c=$(run_to 8 "$H53_WL" -i "$H53_IFACE" channel 2>/dev/null | "$H53_BB" awk '/current mac channel/{print $NF}')
  case "$_c" in
    1|6|149) echo "$_c"; return 0 ;;
    *) echo "UNKNOWN"; return 1 ;;
  esac
}
fw13() { run_to 8 "$H53_SVC" call wifi 30 2>/dev/null | "$H53_BB" grep -q "0000000d"; }
iface_up() { _s=$(cat "$H53_NETDIR/$H53_IFACE/operstate" 2>/dev/null); [ "$_s" = "up" ] || [ "$_s" = "unknown" ]; }

# Enumerate processes ONCE, preserving ps exit status. PS_RC != 0 OR empty output => UNKNOWN enumeration
# (must never be collapsed into "no owner"). Do NOT pipe ps|awk (that would discard ps's failure status).
scan_ps() {
  PS_RAW=$(run_to 6 "$H53_BB" ps 2>/dev/null); PS_RC=$?
  [ -n "$PS_RAW" ] || PS_RC=1
  return 0
}
# Match only the declared command column, never arguments: H53's BusyBox timeout monitors retain
# hostapd_cli in argv, and grep/awk can also mention daemon names. Unknown headers yield no candidates
# so health/verified ownership fail closed. The live H53 header is PID USER COMMAND; host test fixtures
# also exercise a different declared column order without assuming old toolbox layouts are identical.
_pids_matching() {
  echo "$PS_RAW" | "$H53_BB" awk -v re="$1" '
    NR==1 {for(i=1;i<=NF;i++){h=toupper($i); if(h=="PID")p=i; if(h=="COMMAND"||h=="CMD"||h=="NAME")c=i} next}
    p && c && $p ~ /^[0-9]+$/ && $c ~ re {print $p}'
}
hostapd_pids() { _pids_matching '^(/system/bin/)?[h]ostapd$|^[[][h]ostapd[]]$'; }
netd_pids()    { _pids_matching '^(/system/bin/)?[n]etd$|^[[][n]etd[]]$'; }
netd_pid()     { netd_pids | "$H53_BB" awk 'NR==1{print}'; }
# Resolve netd's pid AND prove its identity: exactly one ps match, readable /proc stat whose comm is
# (netd), not a zombie. Prints the verified pid (rc0) or nothing (rc1) on unknown/ambiguous/mismatch.
# (A hostapd zombie's PPID must match a PROVEN netd before we trust netd ownership — a name-only ps match,
# a missing stat, a mismatched comm, or two "netd" matches must NOT count as proof.)
verified_netd_pid() {
  _cnt=0; _vp=""
  for _c in $(netd_pids); do _cnt=$(( _cnt + 1 )); _vp="$_c"; done
  [ "$_cnt" = 1 ] || { return 1; }
  _vl=$("$H53_BB" awk 'NR==1{print; exit}' "$H53_PROC/$_vp/stat" 2>/dev/null)
  [ -n "$_vl" ] || return 1
  case "$_vl" in *"(netd)"*) ;; *) return 1 ;; esac
  _vs=$("$H53_BB" awk '{print $3}' "$H53_PROC/$_vp/stat" 2>/dev/null)
  [ -n "$_vs" ] && [ "$_vs" != "Z" ] || return 1
  echo "$_vp"; return 0
}
# positional /proc/<pid>/stat fields: $3=state, $4=ppid. Safe because the only comms we gate on —
# (hostapd) and (netd) — contain no spaces; a space-bearing comm would misalign these (not a concern here).
stat_field() { [ -n "$1" ] || return 1; "$H53_BB" awk -v n="$2" '{print $n}' "$H53_PROC/$1/stat" 2>/dev/null; }
proc_state() { stat_field "$1" 3; }
proc_ppid()  { stat_field "$1" 4; }

# live iff enumeration SUCCEEDED and SOME hostapd candidate has a readable (hostapd) stat with state != Z.
# A failed/timed-out ps (unknown) returns not-live (fail-safe for health; never implies "dead/clearable").
hostapd_live() {
  scan_ps
  [ "$PS_RC" = 0 ] || return 1
  for _p in $(hostapd_pids); do
    _line=$("$H53_BB" awk 'NR==1{print; exit}' "$H53_PROC/$_p/stat" 2>/dev/null)
    [ -n "$_line" ] || continue
    case "$_line" in *"(hostapd)"*) ;; *) continue ;; esac
    _st=$("$H53_BB" awk '{print $3}' "$H53_PROC/$_p/stat" 2>/dev/null)
    [ -n "$_st" ] && [ "$_st" != "Z" ] && return 0
  done
  return 1
}

# Is ndc stop/start SAFE and WARRANTED? Only when: enumeration SUCCEEDED, there is NO live hostapd, and
# EVERY hostapd candidate is a netd-owned zombie with at least one present. Any unknown enumeration,
# any unreadable/identity-mismatched stat, any live owner, or any non-netd-owned process => REFUSE.
# ("Cannot see it" is never "it is dead"; a first zombie never excuses a later live owner.)
stale_clear_warranted() {
  scan_ps
  if [ "$PS_RC" != 0 ]; then log "STALE-GATE refuse: ps enumeration UNKNOWN (rc=$PS_RC) — cannot prove absence"; return 1; fi
  _nd=$(verified_netd_pid) || { log "STALE-GATE refuse: netd identity unverified (unknown/ambiguous/mismatch/zombie)"; return 1; }
  _zcount=0
  for _p in $(hostapd_pids); do
    _line=$("$H53_BB" awk 'NR==1{print; exit}' "$H53_PROC/$_p/stat" 2>/dev/null)
    [ -n "$_line" ] || { log "STALE-GATE refuse: hostapd pid=$_p stat unreadable (unknown)"; return 1; }
    case "$_line" in *"(hostapd)"*) ;; *) log "STALE-GATE refuse: pid=$_p identity mismatch [$_line]"; return 1 ;; esac
    _st=$("$H53_BB" awk '{print $3}' "$H53_PROC/$_p/stat" 2>/dev/null)
    _pp=$("$H53_BB" awk '{print $4}' "$H53_PROC/$_p/stat" 2>/dev/null)
    [ "$_st" = "Z" ] || { log "STALE-GATE refuse: live hostapd pid=$_p state=$_st — will not stop a live owner"; return 1; }
    { [ -n "$_nd" ] && [ "$_pp" = "$_nd" ]; } || { log "STALE-GATE refuse: zombie pid=$_p ppid=$_pp not netd($_nd)"; return 1; }
    _zcount=$(( _zcount + 1 ))
  done
  [ "$_zcount" -ge 1 ] || { log "STALE-GATE refuse: no proven netd-owned zombie (candidates=$_zcount)"; return 1; }
  log "STALE-GATE warranted: enumeration ok, no live owner, $_zcount netd-owned zombie hostapd"
  return 0
}

ap_healthy() {
  _rc=$(real_chan) || { log "HEALTH real_chan=UNKNOWN raw=[$(raw_chanspec)] -> NOT healthy"; return 1; }
  [ "$_rc" = "6" ] || { log "HEALTH real_chan=$_rc != 6 -> NOT healthy"; return 1; }
  fw13 || { log "HEALTH fw_state!=13 -> NOT healthy"; return 1; }
  hostapd_live || { log "HEALTH hostapd not live / zombie / unreadable -> NOT healthy"; return 1; }
  iface_up || { log "HEALTH iface $H53_IFACE not up -> NOT healthy"; return 1; }
  _hf=$(hc_freq); [ "$_hf" = "2437" ] || log "HEALTH NOTE hostapd cached freq=[$_hf] diverges from real ch6 (informational only)"
  return 0
}

chanspec_for() { case "$1" in 1) echo "2g1" ;; 6) echo "2g6" ;; 149) echo "5g149/20" ;; *) echo "" ;; esac; }
# NOTE: wl_csa is always invoked in a command substitution (a subshell), so it must NOT try to set
# parent state like DID_WRITE here — that is set by the caller (switch_to / recover) in parent scope.
wl_csa() {
  _cs=$(chanspec_for "$1"); [ -n "$_cs" ] || { echo "wl_csa: no chanspec for $1"; return 2; }
  run_to 10 "$H53_WL" -i "$H53_IFACE" csa "$CSA_MODE" "$CSA_COUNT" "$_cs" 2>&1
}

guard() {
  [ "$STOP" = 1 ] && { log "GUARD stop-flag -> abort"; return 1; }
  _n=$(now_uptime) || { log "GUARD clock-UNKNOWN -> stop"; STOP=1; return 1; }
  if [ "$_n" -ge "$DEADLINE" ]; then log "GUARD deadline reached ($_n >= $DEADLINE) -> stop"; STOP=1; return 1; fi
  return 0
}

switch_to() {
  _t="$1"
  guard || { log "SWITCH->$_t SKIPPED (deadline/cancel)"; return 3; }
  DID_WRITE=1   # a wireless write is about to be issued (parent scope; wl_csa runs in a subshell)
  _out=$(wl_csa "$_t"); _brc=$?
  log "SWITCH->$_t backend_rc=$_brc out=[$_out] hc_freq=[$(hc_freq)] raw_chanspec=[$(raw_chanspec)]"
  if [ "$_brc" != 0 ]; then log "SWITCH->$_t FAIL backend_rc=$_brc"; return 1; fi
  case "$_out" in *[Ee]rror*|*"not supported"*|*[Uu]nsupported*|*[Ff]ail*) log "SWITCH->$_t FAIL error text"; return 1 ;; esac
  sleep "$SETTLE"
  _now=$(real_chan)
  if [ "$_now" = "$_t" ]; then log "SWITCH->$_t OK real_chan=$_now"; return 0; fi
  log "SWITCH->$_t FAIL real_chan=$_now != $_t"; return 1
}

# idempotent, single recovery. NOT deadline-gated (must run past deadline). Only ever called when DID_WRITE.
recover() {
  [ "$RECOVERED" = 1 ] && return "$RECOVER_RC"
  log "RECOVER begin"
  if ap_healthy; then log "RECOVER already healthy real_chan=6"; RECOVERED=1; RECOVER_RC=0; return 0; fi
  _o=$(wl_csa 6); log "RECOVER wl_csa->6 rc=$? out=[$_o]"; sleep "$SETTLE"
  if ap_healthy; then log "RECOVER ok via backend"; RECOVERED=1; RECOVER_RC=0; return 0; fi
  log "RECOVER escalate framework setWifiApEnabled(null,false) then (null,true)"
  run_to 12 "$H53_SVC" call wifi 29 i32 0 i32 0 >/dev/null 2>&1; sleep 4
  run_to 12 "$H53_SVC" call wifi 29 i32 0 i32 1 >/dev/null 2>&1; sleep 7
  if ap_healthy; then log "RECOVER ok via framework"; RECOVERED=1; RECOVER_RC=0; return 0; fi
  # conditional stale cleanup: ONLY when stale_clear_warranted() proves (complete enumeration, no live
  # owner, every hostapd candidate a netd-owned zombie). Unknown/any-live/mismatch => refuse.
  if stale_clear_warranted; then
    log "RECOVER stale-clear -> ndc stopap/startap"
    run_to 12 "$H53_NDC" softap stopap >/dev/null 2>&1
    run_to 12 "$H53_NDC" softap startap >/dev/null 2>&1
    sleep 6
    if ap_healthy; then log "RECOVER ok after stale-clear"; RECOVERED=1; RECOVER_RC=0; return 0; fi
  else
    log "RECOVER skip stale-clear -> NOT stopping a possibly-live / unknown / non-netd AP"
  fi
  log "RECOVER_FAILED real_chan=[$(real_chan)] fw13=$(fw13 && echo y || echo n) -> MANUAL INTERVENTION NEEDED"
  RECOVERED=1; RECOVER_RC=1; return 1
}

on_term() { log "SIGNAL TERM/INT -> stop (current foreground control cmd, if any, is already reaped before next step)"; STOP=1; }

acquire_lock() {
  if "$H53_BB" mkdir "$LOCKDIR" 2>/dev/null; then
    { echo "pid=$$"; echo "rundir=$RUNDIR"; echo "start_uptime=$(now_uptime 2>/dev/null)"; } > "$LOCKDIR/owner" 2>/dev/null
    HELD_LOCK=1; return 0
  fi
  return 1
}
release_lock() { [ "$HELD_LOCK" = 1 ] && rm -rf "$LOCKDIR" 2>/dev/null; HELD_LOCK=0; }
# read-only hint about an existing lock's owner (never removes anything; busybox awk, no bare tr)
lock_hint() {
  _op=$("$H53_BB" awk -F= '/^pid=/{print $2; exit}' "$LOCKDIR/owner" 2>/dev/null)
  if [ -n "$_op" ] && [ -d "$H53_PROC/$_op" ]; then echo "owner pid=$_op ALIVE"
  elif [ -n "$_op" ]; then echo "owner pid=$_op NOT alive (stale; a human may: rm -rf $LOCKDIR)"
  else echo "owner unknown"; fi
}

# =========================== _run (the detached controller) ===========================
if [ "${1:-}" = "_run" ]; then
  MODE="$2"; RUNDIR="$3"; BUDGET="$4"; [ -n "${5:-}" ] && DWELL="$5"
  "$H53_BB" mkdir -p "$RUNDIR" 2>/dev/null || mkdir -p "$RUNDIR" 2>/dev/null
  R="$RUNDIR/result.txt"; : >> "$R"
  trap '' HUP
  trap 'release_lock' EXIT
  trap on_term TERM INT

  _start=$(now_uptime) || { log "ABORT clock unknown at start -> refuse"; echo "RESULT_DIR=$RUNDIR"; exit 2; }
  DEADLINE=$(( _start + BUDGET ))
  log "RUN start mode=$MODE start_uptime=$_start budget=$BUDGET deadline=$DEADLINE dwell=$DWELL backend=wl pid=$$"

  # cross-instance exclusion BEFORE any wireless write
  if ! acquire_lock; then
    log "ABORT another controller holds the lock: $LOCKDIR ($(lock_hint)) -> refusing (not force-removing unknown lock)"
    echo "RESULT_DIR=$RUNDIR"; exit 3
  fi
  log "LOCK acquired $LOCKDIR"

  # baseline: must be healthy, read-only. If not, REFUSE. Do NOT recover (we have not written anything).
  if ! ap_healthy; then
    log "ABORT baseline NOT healthy (real_chan=[$(real_chan)]). This tool has issued NO wireless write -> refusing; NOT running recovery (will not alter external state)."
    echo "RESULT_DIR=$RUNDIR"; exit 2
  fi

  SAME_OK=0; CROSS_OK=0; REACHED_149=0
  if switch_to 1; then
    if switch_to 6; then SAME_OK=1; fi
  fi
  log "C1 SAME_OK=$SAME_OK"

  # REACHED_149 is a FACT (did the radio reach 5GHz at all); CROSS_OK is a VERDICT (a complete, observed,
  # cleanly-reverted cross trial). A cancelled/deadline-cut DWELL or a failed revert must NOT pass as a
  # cross trial even though recovery restores a healthy AP.
  REACHED_149=0; DWELL_FULL=0; REVERT_OK=0
  if [ "$MODE" = "cross" ] && [ "$SAME_OK" = 1 ] && [ "$STOP" != 1 ]; then
    if switch_to 149; then
      REACHED_149=1
      log "C2 REACHED real_chan=149 (5GHz). On-car: operator verifies iPhone + CarPlay during DWELL. Offline: not observed."
      _dw=0
      while [ "$_dw" -lt "$DWELL" ]; do guard || { log "C2 DWELL cut short by deadline/cancel at ${_dw}s/${DWELL}s"; break; }; sleep 1; _dw=$(( _dw + 1 )); done
      [ "$_dw" -ge "$DWELL" ] && DWELL_FULL=1
      log "C2 DWELL observed ${_dw}s/${DWELL}s (full=$DWELL_FULL); reverting"
      if switch_to 6; then REVERT_OK=1; else log "C2 revert->6 failed; recovery will handle"; fi
      if [ "$REACHED_149" = 1 ] && [ "$DWELL_FULL" = 1 ] && [ "$REVERT_OK" = 1 ] && [ "$STOP" != 1 ]; then
        CROSS_OK=1
      else
        log "C2 INCOMPLETE: reached149=$REACHED_149 dwell_full=$DWELL_FULL revert_ok=$REVERT_OK stop=$STOP -> NOT a passed cross trial (will exit non-zero even if recovery is healthy)"
      fi
    fi
  fi
  log "C2 REACHED_149=$REACHED_149 CROSS_OK=$CROSS_OK"

  if [ "$DID_WRITE" = 1 ]; then
    recover
  else
    log "RECOVER skipped: this tool issued no wireless write (nothing to roll back)"
  fi

  _fin=$(real_chan); _h=$(ap_healthy >/dev/null 2>&1 && echo y || echo n)
  log "RUN RESULT mode=$MODE SAME_OK=$SAME_OK REACHED_149=$REACHED_149 CROSS_OK=$CROSS_OK did_write=$DID_WRITE final_real_chan=[$_fin] healthy=$_h recover_rc=$RECOVER_RC"
  echo "RESULT_DIR=$RUNDIR"

  if [ "$_h" != "y" ]; then exit 2; fi
  if [ "$MODE" = "same" ]; then [ "$SAME_OK" = 1 ] && exit 0 || exit 1; fi
  { [ "$SAME_OK" = 1 ] && [ "$CROSS_OK" = 1 ]; } && exit 0 || exit 1
fi

# =========================== probe (read-only, foreground) ===========================
if [ "${1:-}" = "probe" ]; then
  R="/dev/stdout"
  echo "=== PROBE (read-only) ==="
  echo "tools: busybox=$([ -x $H53_BB ] && echo ok || echo MISSING) wl=$([ -x $H53_WL ] && echo ok || echo MISSING) hostapd_cli=$([ -x $H53_HC ] && echo ok || echo MISSING)"
  echo "busybox timeout self-test: -t1 sleep3 -> rc=$(run_to 1 $H53_BB sleep 3 >/dev/null 2>&1; echo $?) (expect 137 on-car)"
  echo "now_uptime=$(now_uptime 2>/dev/null || echo UNKNOWN)"
  echo "real_chan=$(real_chan)  raw_chanspec=[$(raw_chanspec)]"
  echo "hostapd_cached_freq=[$(hc_freq)] (divergence from real is informational only)"
  echo "fw_state_13=$(fw13 && echo y || echo n)"
  scan_ps; echo "ps_enum_rc=$PS_RC hostapd_pids=[$(hostapd_pids | "$H53_BB" awk '{printf "%s ",$0}')] netd_pid=[$(netd_pid)] hostapd_live=$(hostapd_live && echo y || echo n) stale_clear_warranted=$(stale_clear_warranted >/dev/null 2>&1 && echo y || echo n)"
  echo "iface_up=$(iface_up && echo y || echo n)"
  echo "ap_healthy=$(ap_healthy >/dev/null 2>&1 && echo y || echo n)"
  echo "lock_present=$([ -d "$LOCKDIR" ] && echo "yes ($(lock_hint))" || echo no)"
  echo "--- wl csa usage (read-only; confirms private subcommand token) ---"
  run_to 6 "$H53_WL" -i "$H53_IFACE" csa 2>&1
  echo "=== PROBE DONE ==="
  exit 0
fi

# =========================== start (launcher: detaches the controller) ===========================
if [ "${1:-}" = "start" ]; then
  MODE="${2:-}"
  case "$MODE" in same) MINB=$MIN_SAME; DEF=120 ;; cross) MINB=$MIN_CROSS; DEF=180 ;; *) echo "usage: $0 start <same|cross> [budget] [dwell]"; exit 2 ;; esac
  BUDGET="${3:-$DEF}"; DW="${4:-$DWELL}"
  case "$BUDGET" in ''|*[!0-9]*|0[0-9]*) echo "ABORT budget not a plain integer: $BUDGET"; exit 2 ;; esac
  case "$DW" in ''|*[!0-9]*|0[0-9]*) echo "ABORT dwell not a plain integer: $DW"; exit 2 ;; esac
  [ "$BUDGET" -ge "$MINB" ] || { echo "ABORT budget=$BUDGET < min $MINB for mode $MODE"; exit 2; }
  if [ "$MODE" = cross ]; then [ "$BUDGET" -ge $(( DW + 40 )) ] || { echo "ABORT cross budget=$BUDGET must be >= dwell+40 ($(( DW + 40 )))"; exit 2; }; fi
  if [ -d "$LOCKDIR" ]; then echo "ABORT a controller appears to be running (lock: $LOCKDIR; $(lock_hint)). Not starting. If the owner is dead, remove the lock manually."; exit 3; fi
  _u=$(now_uptime) || { echo "ABORT clock unreadable ($H53_UPTIME); refusing to start"; exit 2; }
  RUNDIR="$H53_RUNROOT/geely-csa-$_u-$$"
  "$H53_BB" mkdir -p "$RUNDIR" 2>/dev/null
  : > "$RUNDIR/result.txt"
  ( "$H53_SH" "$SELF" _run "$MODE" "$RUNDIR" "$BUDGET" "$DW" </dev/null >>"$RUNDIR/controller.log" 2>&1 & )
  echo "RESULT_DIR=$RUNDIR"
  echo "controller detached (mode=$MODE budget=$BUDGET dwell=$DW). Read $RUNDIR/result.txt for progress/verdict."
  exit 0
fi

# =========================== status (read-only) ===========================
if [ "${1:-}" = "status" ]; then
  RUNDIR="${2:-}"
  [ -n "$RUNDIR" ] && [ -f "$RUNDIR/result.txt" ] || { echo "usage: $0 status <RESULT_DIR>"; exit 2; }
  cat "$RUNDIR/result.txt"
  exit 0
fi

echo "usage: $0 {probe | start <same|cross> [budget] [dwell] | status <RESULT_DIR>}"
exit 2
