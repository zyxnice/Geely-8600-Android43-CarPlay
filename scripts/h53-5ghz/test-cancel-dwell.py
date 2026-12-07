#!/usr/bin/env python3
"""Real-process cancel-during-DWELL regression for csa-ctl.sh's cross flow.

Runs the ACTUAL _run cross flow (guard, TERM trap, DWELL loop, verdict/exit branch) under a real /bin/sh with
a REAL /bin/sleep DWELL and a REAL SIGTERM delivered while the controller is in the 5GHz observation window.
Only the radio/health is modeled (switch_to/recover/ap_healthy/real_chan overridden, instant); the monotonic
clock is a real-time-advancing file (this host has no /proc/uptime). Asserts the FIXED behavior: reaching 149
is recorded as a FACT, but a DWELL cut short by cancel is NOT a passed cross trial -> CROSS_OK=0, an explicit
INCOMPLETE log, and a NON-ZERO exit, even though recovery leaves the AP healthy. No radio/device/network; no
API18/RF/CarPlay claim.

Usage: test-cancel-dwell.py [path-to-csa-ctl.sh] [out.json]
"""
import os, sys, signal, time, tempfile, subprocess, json, hashlib, shutil

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "csa-ctl.sh")
text = open(SRC).read()
prefix = text.split("# =========================== _run (the detached controller)")[0]
run_body = text[text.index('if [ "${1:-}" = "_run" ]; then'):text.index("# =========================== probe")]

d = tempfile.mkdtemp(prefix="h53-cancel-")
updater = None; p = None
try:
    bb = os.path.join(d, "bb"); open(bb, "w").write('#!/bin/sh\nc="$1"; shift; exec "$c" "$@"\n'); os.chmod(bb, 0o755)
    uptime = os.path.join(d, "uptime")
    open(uptime, "w").write("1000.00\n")
    # real-time-advancing monotonic clock file (this host has no /proc/uptime)
    upd = os.path.join(d, "updater.py")
    open(upd, "w").write(
        "import time,sys\n"
        "base=time.monotonic()\n"
        "f=sys.argv[1]\n"
        "while True:\n"
        "    open(f,'w').write('%.2f\\n' % (1000.0+time.monotonic()-base))\n"
        "    time.sleep(0.1)\n")
    updater = subprocess.Popen([sys.executable, upd, uptime])
    runner = os.path.join(d, "runner.sh")
    open(runner, "w").write(prefix + """
ap_healthy() { return 0; }
real_chan() { echo 6; }
switch_to() { guard || { log "SWITCH->$1 SKIPPED (deadline/cancel)"; return 3; }; DID_WRITE=1; log "MODELED_SWITCH->$1"; return 0; }
recover() { log 'MODELED_RECOVERY healthy'; RECOVERED=1; RECOVER_RC=0; return 0; }
""" + run_body)
    rundir = os.path.join(d, "run")
    env = dict(os.environ); env["PATH"] = "/usr/bin:/bin"; env["H53_BB"] = bb
    env["H53_RUNROOT"] = d; env["H53_UPTIME"] = uptime
    p = subprocess.Popen(["/bin/sh", runner, "_run", "cross", rundir, "180", "20"],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
    rf = os.path.join(rundir, "result.txt")
    reached = False
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        if os.path.exists(rf) and "C2 REACHED real_chan=149" in open(rf).read():
            reached = True; break
        time.sleep(0.01)
    err_txt = ""
    if not reached:
        try: p.send_signal(signal.SIGKILL)
        except Exception: pass
        o, e = p.communicate(timeout=5)
        print("FATAL: controller never reached the 149 observation window"); print("stderr:", e.decode())
        print("trace:", open(rf).read() if os.path.exists(rf) else "(no result.txt)")
        sys.exit(3)
    os.kill(p.pid, signal.SIGTERM)                 # cancel while in DWELL
    out, err = p.communicate(timeout=15)
    trace = open(rf).read()
finally:
    for proc in (p, updater):
        if proc:
            if proc.poll() is None:
                proc.kill()
            # Reap only our exact child handles before removing the fixture they can still access.
            proc.wait(timeout=5)
    shutil.rmtree(d, ignore_errors=True)

checks = {
    "reached_fact_logged": "C2 REACHED real_chan=149" in trace,
    "dwell_cut_short_logged": "C2 DWELL cut short" in trace,
    "incomplete_logged": "C2 INCOMPLETE" in trace,
    "cross_ok_zero": "CROSS_OK=0" in trace,
    "reached_flag_in_result": "REACHED_149=1" in trace,
    "exit_nonzero": p.returncode != 0,
    "recovery_healthy": "healthy=y" in trace,
}
ok = all(checks.values())
result = {
    "source_sha256": hashlib.sha256(open(SRC, "rb").read()).hexdigest(),
    "scope": "Actual _run cross flow (guard/TERM-trap/DWELL/verdict/exit) under real /bin/sh with real "
             "/bin/sleep + real SIGTERM mid-DWELL; monotonic clock is a real-time file. switch_to/recover/"
             "health modeled. No radio/device/API18/RF.",
    "runner_exit": p.returncode, "checks": checks, "trace": trace,
}
print(json.dumps(result, indent=2))
if len(sys.argv) > 2:
    open(sys.argv[2], "w").write(json.dumps(result, indent=2))
print("\nCANCEL-DWELL:", "PASS" if ok else "FAIL",
      "(", {k: v for k, v in checks.items() if not v} or "all checks true", ")")
sys.exit(0 if ok else 1)
