# H53 5GHz CSA controller (`scripts/h53-5ghz/`)

Offline-developed candidate for making the Geely H53 head unit's Wi-Fi SoftAP run on 5GHz **at runtime**
while keeping the framework AP owner (`WifiStateMachine`) ENABLED and the existing netd-tether dnsmasq up.
Channel changes use the Broadcom **private `wl` CSA** path (independent of nl80211, which does not advertise
`CHANNEL_SWITCH` on this device).

> **Status: offline control-logic only.** Real 5GHz operation, iPhone association, CarPlay media/picture/
> touch, and reconnect have **NOT** been validated on the car. That acceptance is deferred until the vehicle
> is reconnected. A green test run here proves the *control logic*, not firmware/driver/RF behavior.

## Files
- `csa-ctl.sh` — the controller. The **sole** wireless-command executor. Operator only `start`s it and reads
  results; the operator issues no `wl`/`hostapd_cli`/`service`/`ndc` commands.
- `test-csa-ctl.sh` — end-to-end offline harness. Drives the **unmodified** `csa-ctl.sh` with env-overridden
  tool paths pointing at stub binaries that model radio/process/framework state. Covers the happy paths, each
  prior P1's failure scenario, the real detached `start` launcher (S), simultaneous duplicate `start` with a
  single writer (T), and the head/tr-absent toolbox portability case (N). T uses a bounded test-side barrier
  so both controllers reach the actual atomic `mkdir`; fixture timeouts fail the test. S/T wait for the
  exact controller PIDs to exit before resetting shared state. The 43-check harness invokes all three
  sub-suites below as mandatory steps. Raw traces go to `./_traces/` (git-ignored, delivered separately).
- `test-process-gates.sh` — witnesses for the process-enumeration / stale-clear gate, run against the ACTUAL
  source functions under a real POSIX shell with only the process table stubbed (ps-timeout, first-zombie +
  second-live, unreadable stat, legit netd-zombie, no-hostapd). Asserts the fixed REFUSE/WARRANT decisions.
- `test-signal-regression.py` — self-contained real-process signal regression: a real `/bin/sh` runner + real
  `/bin/sleep` child + real SIGTERM, with a barrier so the signal lands while the child is alive. Reproduces
  the retired pure-shell `&`+wait race AND verifies the current foreground `run_to` does not race (child
  finishes before recovery; runner exit 0; empty stderr). The only host analogue is the `busybox timeout`
  applet, modeled by a foreground Python subprocess — not a claim about the real BusyBox implementation.
- `test-cancel-dwell.py` — self-contained real-process cancel regression: runs the actual cross flow with a
  real `/bin/sleep` DWELL and a real SIGTERM mid-observation, and asserts that reaching 149 is logged as a
  FACT but a cut-short DWELL is NOT a passed cross trial (`CROSS_OK=0`, explicit `C2 INCOMPLETE`, non-zero
  exit) even though recovery leaves the AP healthy.

## Design (why this shape)
- **Single detached controller, no watchdog.** Switch-authority and recovery-authority are the same single
  sequential process, so there is no switch-vs-recover race (the earlier main+watchdog design had one).
- **Foreground `busybox timeout -t N -s 9`** for every control command. The earlier pure-shell `&`+`wait`
  timer let a TERM interrupt `wait` (return 143) while the child was still alive, so recovery raced a late
  write. Foreground means the next statement only runs after the child is fully reaped. (Regression: Windows'
  `repro-run-to-signal.py` reproduces the race on the retired source and **does not** reproduce it here.)
- **Real hardware oracle = `wl` channel**, strictly `{1,6,149}`. `hostapd_cli status` cached freq is logged
  for divergence but is never a success/health criterion. Unknown oracle ⇒ not healthy ⇒ recovery.
- **Monotonic `/proc/uptime` deadline**; an unreadable/corrupt clock is fail-safe (stop). No switch after the
  deadline or a TERM/INT.
- **Cross-instance exclusion** via an atomic `mkdir` lock; a second `start` is refused. An unknown/stale lock
  is reported, never force-removed.
- **Recovery is idempotent and single-owner**: no-op if already healthy → `wl csa`→6 → framework
  `setWifiApEnabled` off/on → **conditional** `ndc` stop/start gated by `stale_clear_warranted()`. That gate
  enumerates `ps` **once with its exit status preserved** (a failed/timed-out `ps` is UNKNOWN, never "no
  owner"), inspects **every** hostapd candidate's `/proc/<pid>/stat`, and warrants cleanup only when
  enumeration succeeded, there is **no** live hostapd, and every candidate is a netd-owned zombie. Any
  unknown enumeration, unreadable/mismatched stat, any live owner, or any non-netd owner ⇒ refuse. It never
  stops a possibly-live AP; if it cannot restore, it reports `RECOVER_FAILED … MANUAL INTERVENTION NEEDED`
  and exits non-zero.
- **Baseline / no-write refusal**: if no healthy baseline, or the tool has issued no wireless write, it
  refuses and does **not** run recovery (it must not alter external state it never touched).
- **Uncovered boundary**: platform SIGKILL/OOM of the controller. A second concurrent recoverer is
  deliberately NOT added (that would reinstate a dual-owner race). Worst case: a SIGKILL during C2 could
  leave the AP on 5GHz until manual recovery. Stated honestly; not claimed as covered.

## On-car usage (operator; run as root)
```
sh csa-ctl.sh probe                 # read-only: tools, real channel, oracle, lock, wl csa token
sh csa-ctl.sh start same            # same-band gate 6->1->6 (detached); then:
sh csa-ctl.sh status <RESULT_DIR>   # read the verdict/trace
# only if same passed and you want to try 5GHz:
sh csa-ctl.sh start cross 180 20    # 6->1->6 gate, then 6->149, DWELL 20s to observe iPhone+CarPlay, revert
```
`start` prints `RESULT_DIR=…`; read `RESULT_DIR/result.txt` for the live trace and final `RUN RESULT` verdict.

## Run the offline tests
```
bash test-csa-ctl.sh      # needs bash + python3; runs all three suites; exits non-zero on any failure.
# (sub-suites can also be run directly:)
bash test-process-gates.sh
python3 test-signal-regression.py
```

## Boundaries
No writes to `/system`, `/data/misc/wifi/hostapd.conf`, country code, or firmware; no reflash; no `fwreload`.
No business/USB/volume/UI changes. See `docs/H53-5GHZ-CSA-20261207.md` for the full execution/recovery/
boundary record and the evidence chain.
