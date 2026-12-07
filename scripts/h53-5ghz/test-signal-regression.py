#!/usr/bin/env python3
"""Self-contained real-process signal regression for csa-ctl.sh's run_to.

Drives a REAL /bin/sh runner with a REAL /bin/sleep child and a REAL SIGTERM, with a barrier so the TERM is
sent only while the child is still running. It (a) reproduces the RETIRED pure-shell `&`+wait run_to race
(recovery begins while a control child is still alive -> late write), and (b) verifies the CURRENT source's
foreground `busybox timeout` run_to does NOT race (child finishes before recovery; runner exits 0; stderr
empty). Nothing here mocks sleep/wait/kill. The ONLY host analogue is the busybox `timeout` applet, modeled
by a foreground python subprocess with a hard timeout (NOT a claim about the real BusyBox implementation).
No radio/device/network; no API18/RF/CarPlay claim.

Usage: test-signal-regression.py [path-to-csa-ctl.sh]   (defaults to ./csa-ctl.sh next to this file)
Exit 0 iff the old race reproduces AND the new function is clean.
"""
import os, sys, signal, time, tempfile, subprocess, json, hashlib, shutil

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "csa-ctl.sh")
text = open(SRC).read()

# Extract the CURRENT run_to (a single-line definition) verbatim from the source.
new_run_to = None
for line in text.splitlines():
    if line.lstrip().startswith("run_to()"):
        new_run_to = line
        break
if not new_run_to:
    print("FATAL: could not find run_to() in", SRC); sys.exit(3)

# The RETIRED pure-shell timer (known-bad), reproduced verbatim for the old-race witness.
old_run_to = r'''run_to() {
  _to="$1"; shift
  "$@" &
  _cmdpid=$!
  ( _i=0
    while kill -0 "$_cmdpid" 2>/dev/null; do
      _i=$((_i + 1))
      if [ "$_i" -ge "$_to" ]; then kill -9 "$_cmdpid" 2>/dev/null; break; fi
      sleep 1
    done ) >/dev/null 2>&1 &
  _killpid=$!
  wait "$_cmdpid" 2>/dev/null
  _rc=$?
  kill "$_killpid" 2>/dev/null
  wait "$_killpid" 2>/dev/null
  return "$_rc"
}'''

def run_variant(name, run_to_text):
    d = tempfile.mkdtemp(prefix="h53-sigreg-")
    try:
        events = os.path.join(d, "events"); open(events, "w").close()
        pidf = os.path.join(d, "childpid")
        # busybox `timeout` host analogue: foreground python subprocess with a hard timeout.
        bb = os.path.join(d, "bb")
        open(bb, "w").write(
            "#!/usr/bin/env python3\n"
            "import sys,subprocess\n"
            "a=sys.argv[1:]\n"               # expect: timeout -t N -s S CMD...
            "assert a and a[0]=='timeout'\n"
            "a=a[1:]; N=10\n"
            "while a and a[0] in ('-t','-s'):\n"
            "    if a[0]=='-t': N=int(a[1])\n"
            "    a=a[2:]\n"
            "import subprocess\n"
            "try: sys.exit(subprocess.run(a,timeout=N).returncode)\n"
            "except subprocess.TimeoutExpired: sys.exit(137)\n")
        os.chmod(bb, 0o755)
        # child: REAL /bin/sleep; records its own pid; writes a late marker AFTER sleeping.
        child = os.path.join(d, "child.sh")
        open(child, "w").write(
            '#!/bin/sh\n'
            'echo CHILD_STARTED >> "$1"\n'
            'echo $$ > "$2"\n'
            '/bin/sleep 3\n'
            'echo CHILD_FINISHED >> "$1"\n')
        os.chmod(child, 0o755)
        # runner: traps TERM, defines the run_to variant, runs the control child foreground-style.
        runner = os.path.join(d, "runner.sh")
        open(runner, "w").write(
            '#!/bin/sh\n'
            'EVENTS="$1"; CHILD="$2"; PIDF="$3"\n'
            'on_term() { echo TERM_HANDLED >> "$EVENTS"; }\n'
            'trap on_term TERM\n'
            + run_to_text + '\n'
            'run_to 8 /bin/sh "$CHILD" "$EVENTS" "$PIDF"\n'
            'echo RUN_TO_RETURNED:$? >> "$EVENTS"\n'
            'echo RECOVERY_BEGAN >> "$EVENTS"\n')
        os.chmod(runner, 0o755)
        env = dict(os.environ); env["H53_BB"] = bb
        p = subprocess.Popen(["/bin/sh", runner, events, child, pidf],
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
        # barrier: wait until the child has started AND is still alive, then signal.
        child_alive_when_signaled = False
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            ev = open(events).read()
            if "CHILD_STARTED" in ev and os.path.exists(pidf):
                try:
                    cpid = int(open(pidf).read().strip())
                    os.kill(cpid, 0)             # raises if not alive
                    child_alive_when_signaled = True
                except Exception:
                    child_alive_when_signaled = False
                break
            time.sleep(0.02)
        with open(events, "a") as f:
            f.write("SIGNAL_SENT\n")
        os.kill(p.pid, signal.SIGTERM)           # signal ONLY the runner
        out, err = p.communicate(timeout=15)
        ev = open(events).read().splitlines()
        return {"events": ev, "runner_exit": p.returncode, "stderr": err.decode(),
                "child_alive_when_signaled": child_alive_when_signaled}
    finally:
        shutil.rmtree(d, ignore_errors=True)

def idx(ev, x):
    return ev.index(x) if x in ev else -1

old = run_variant("old", old_run_to)
new = run_variant("new", new_run_to)

# old race: recovery began BEFORE the control child finished.
old_reproduced = (idx(old["events"], "RECOVERY_BEGAN") != -1 and idx(old["events"], "CHILD_FINISHED") != -1
                  and idx(old["events"], "RECOVERY_BEGAN") < idx(old["events"], "CHILD_FINISHED"))
# new fixed: child finished BEFORE recovery; trap handled; signaled while child alive; clean exit/stderr.
new_e = new["events"]
new_fixed = (new["child_alive_when_signaled"]
             and idx(new_e, "CHILD_FINISHED") != -1 and idx(new_e, "RECOVERY_BEGAN") != -1
             and idx(new_e, "CHILD_FINISHED") < idx(new_e, "RECOVERY_BEGAN")
             and "TERM_HANDLED" in new_e
             and idx(new_e, "SIGNAL_SENT") < idx(new_e, "CHILD_FINISHED")
             and new["runner_exit"] == 0
             and new["stderr"] == "")

result = {
    "source_sha256": hashlib.sha256(open(SRC, "rb").read()).hexdigest(),
    "scope": "Real /bin/sh runner + real /bin/sleep child + real SIGTERM. busybox `timeout` modeled by a "
             "foreground python-subprocess host analogue. No radio/device/API18/RF claim. sleep/wait/kill "
             "are NOT mocked.",
    "old_pure_shell": old, "old_race_reproduced": old_reproduced,
    "new_foreground": new, "new_race_fixed": new_fixed,
}
print(json.dumps(result, indent=2))
if len(sys.argv) > 2:
    open(sys.argv[2], "w").write(json.dumps(result, indent=2))
ok = old_reproduced and new_fixed
print("\nSIGNAL-REGRESSION:", "PASS" if ok else "FAIL",
      "(old race reproduced:", old_reproduced, "| new fixed:", new_fixed, ")")
sys.exit(0 if ok else 1)
