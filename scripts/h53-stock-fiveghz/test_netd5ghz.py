#!/usr/bin/env python3
"""Host positive/negative/render tests for netd5ghz.py. Reads the original netd read-only; writes only
into the given output directory. HOST TEST ONLY — validates the patch tool, ELF field math, byte-diff
scope, reversibility, and the GENERATED hostapd.conf text. It does NOT execute ARM, run netd/hostapd, or
prove the vehicle cold-starts 5GHz. Usage: test_netd5ghz.py ORIG OUTDIR"""
import sys, os, struct, hashlib, subprocess, shutil, tempfile

ORIG = sys.argv[1]
OUT = sys.argv[2]
HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "netd5ghz.py")
os.makedirs(OUT, exist_ok=True)
# The output directory belongs to the caller. Only clean a directory created by THIS run;
# a pre-existing OUT/_scratch may contain the read-only original or unrelated user files.
scratch_owner = tempfile.TemporaryDirectory(prefix="netd5ghz-tests-", dir=OUT)
SCR = scratch_owner.name
import importlib.util
spec = importlib.util.spec_from_file_location("netd5ghz", TOOL)
M = importlib.util.module_from_spec(spec)
spec.loader.exec_module(M)

def sha(b): return hashlib.sha256(b).hexdigest()
def run(args):
    return subprocess.run([sys.executable, "-I", TOOL] + args, capture_output=True, text=True)
P = []
F = []
def ok(name, cond):
    (P if cond else F).append(name)
    print(("  PASS" if cond else "  **FAIL**"), name)

orig = open(ORIG, "rb").read()
print("ORIG sha:", sha(orig), "size:", len(orig))

print("\n[1] positive: patch -> verify -> restore")
cand = os.path.join(OUT, "netd.5ghz.candidate")
rp = run(["patch", "--in", ORIG, "--out", cand])
print(rp.stdout.strip())
ok("patch exits 0", rp.returncode == 0)
rv = run(["verify", "--in", ORIG, "--candidate", cand])
print(rv.stdout.strip())
ok("verify exits 0", rv.returncode == 0)
restored = os.path.join(OUT, "netd.restored")
rr = run(["restore", "--candidate", cand, "--out", restored])
ok("restore exits 0", rr.returncode == 0)
ok("restored == original SHA", os.path.exists(restored) and sha(open(restored, "rb").read()) == M.ORIG_SHA)

cb = open(cand, "rb").read()
ok("candidate size unchanged", len(cb) == len(orig))
ok("candidate filesz/memsz = 0x1055e", struct.unpack_from("<I", cb, M.OFF_FILESZ)[0] == 0x1055e and struct.unpack_from("<I", cb, M.OFF_MEMSZ)[0] == 0x1055e)
ok("candidate literal = 0x500a", struct.unpack_from("<I", cb, M.OFF_LIT)[0] == 0x500a)
ok("candidate new template present (channel=149/hw_mode=a)", cb[M.OFF_NEWT:M.OFF_NEWT+126] == M.NEW_TEMPLATE)
ok("candidate original template intact (channel=6/hw_mode=g)", cb[M.OFF_TMPL0:M.OFF_TMPL0+123] == M.ORIG_TEMPLATE)
# every diff byte-region must lie within a planned region (LE fields may diff in only their low bytes)
rngs = M.diff_ranges(orig, cb)
planned = [(M.OFF_FILESZ, M.OFF_FILESZ+8), (M.OFF_LIT, M.OFF_LIT+4), (M.OFF_NEWT, M.NEW_FSZ)]
ok("all diff regions within planned set (%d regions)" % len(rngs),
   all(any(a0 <= s and e <= a1 for a0, a1 in planned) for s, e in rngs))

print("\n[2] negative: reject wrong/unknown version")
bad = bytearray(orig)
bad[0x3000] ^= 0xff   # flip a code byte -> SHA mismatch
badp = os.path.join(SCR, "netd.wrongsha")
open(badp, "wb").write(bad)
r = run(["patch", "--in", badp, "--out", os.path.join(SCR, "x1")])
ok("reject wrong SHA", r.returncode != 0 and "REFUSE" in r.stdout+r.stderr)

print("\n[3] negative: reject already-patched input (preconditions fail)")
r = run(["patch", "--in", cand, "--out", os.path.join(SCR, "x2")])
ok("reject already-patched", r.returncode != 0)

print("\n[4] negative: reject if target gap not zero")
g = bytearray(orig)
g[0x104e0] = 0x41
gp = os.path.join(SCR, "netd.gapdirty")
open(gp, "wb").write(g)
r = run(["patch", "--in", gp, "--out", os.path.join(SCR, "x3")])
ok("reject gap-dirty/unknown", r.returncode != 0)

print("\n[5] negative: restore rejects a non-ours candidate")
r = run(["restore", "--candidate", badp, "--out", os.path.join(SCR, "x4")])
ok("restore rejects foreign file", r.returncode != 0)

print("\n[7] R1: patch refuses same-path / symlink / hardlink alias; input intact")
cin = os.path.join(SCR, "in.bin")
shutil.copyfile(ORIG, cin)
shabefore = sha(open(cin, "rb").read())
r = run(["patch", "--in", cin, "--out", cin])
ok("same-path refused", r.returncode != 0)
ok("same-path left input intact", sha(open(cin, "rb").read()) == shabefore)
# symlink
sl = os.path.join(SCR, "link")
link_ok = True
try: os.symlink(cin, sl)
except (OSError, NotImplementedError): link_ok = False
if link_ok:
    r = run(["patch", "--in", cin, "--out", sl])
    ok("symlink-output refused", r.returncode != 0)
    ok("symlink: input intact", sha(open(cin, "rb").read()) == shabefore)
else:
    print("  SKIP symlink (platform unsupported)")
# hardlink
hl = os.path.join(SCR, "hard")
hlink_ok = True
try: os.link(cin, hl)
except (OSError, NotImplementedError): hlink_ok = False
if hlink_ok:
    r = run(["patch", "--in", cin, "--out", hl])
    ok("hardlink-alias refused", r.returncode != 0)
    ok("hardlink: input intact", sha(open(cin, "rb").read()) == shabefore)
else:
    print("  SKIP hardlink (platform unsupported)")

print("\n[8] R1: patch refuses pre-existing foreign output; leaves it untouched")
foreign = os.path.join(SCR, "foreign.out")
open(foreign, "wb").write(b"SENTINEL-DO-NOT-CLOBBER")
r = run(["patch", "--in", ORIG, "--out", foreign])
ok("foreign-output refused", r.returncode != 0)
ok("foreign-output preserved", open(foreign, "rb").read() == b"SENTINEL-DO-NOT-CLOBBER")

print("\n[9] R1: idempotent re-run on identical existing output does not rewrite (mtime unchanged)")
idem = os.path.join(SCR, "idem.cand")
r1 = run(["patch", "--in", ORIG, "--out", idem])
ok("first patch to new path OK", r1.returncode == 0)
mt1 = os.stat(idem).st_mtime_ns
time_import = __import__("time")
time_import.sleep(1.1)
r2 = run(["patch", "--in", ORIG, "--out", idem])
ok("second patch idempotent OK", r2.returncode == 0 and "idempotent" in r2.stdout)
ok("idempotent: no rewrite (mtime unchanged)", os.stat(idem).st_mtime_ns == mt1)
ok("idempotent: content still the candidate", sha(open(idem, "rb").read()) == M.CAND_SHA)

print("\n[10] R1/strict restore: accepts the exact candidate; rejects any tamper (incl. inside new template)")
r = run(["restore", "--candidate", cand, "--out", os.path.join(SCR, "r.orig")])
ok("restore known candidate OK", r.returncode == 0 and sha(open(os.path.join(SCR, "r.orig"), "rb").read()) == M.ORIG_SHA)
# tamper one byte INSIDE the new template region
tt = bytearray(open(cand, "rb").read())
tt[M.OFF_NEWT+2] ^= 0x01   # flips a char of 'max_num_sta...'
ttp = os.path.join(SCR, "cand.tmpl_tamper")
open(ttp, "wb").write(tt)
r = run(["restore", "--candidate", ttp, "--out", os.path.join(SCR, "r.t1")])
ok("restore rejects new-template tamper", r.returncode != 0)
# tamper one byte in code region
tc = bytearray(open(cand, "rb").read())
tc[0x3000] ^= 0x01
tcp = os.path.join(SCR, "cand.code_tamper")
open(tcp, "wb").write(tc)
r = run(["restore", "--candidate", tcp, "--out", os.path.join(SCR, "r.t2")])
ok("restore rejects code tamper", r.returncode != 0)
# restore refuses to clobber a pre-existing foreign output
r = run(["restore", "--candidate", cand, "--out", foreign])
ok("restore refuses foreign output clobber", r.returncode != 0)
ok("restore: foreign-output preserved", open(foreign, "rb").read() == b"SENTINEL-DO-NOT-CLOBBER")

print("\n[6] render: generated base hostapd.conf from NEW template (host simulation of asprintf)")
# asprintf(&base, FMT, max_num_sta, interface, ssid) — 3 %s in that order
fmt = M.NEW_TEMPLATE[:-1].decode()  # drop trailing NUL
base = fmt % ("8", "wlan0", "DiPlayCar")
print("   ---- base config ----")
print("\n".join("     " + l for l in base.splitlines()))
ok("render: hw_mode=a", "hw_mode=a\n" in base)
ok("render: channel=149", "channel=149\n" in base)
ok("render: no channel=6", "channel=6" not in base)
ok("render: no hw_mode=g", "hw_mode=g" not in base)
ok("render: interface substituted", "interface=wlan0\n" in base)
ok("render: ssid substituted (PSK/SSID flow unchanged)", "ssid=DiPlayCar\n" in base)
ok("render: max_num_sta substituted", "max_num_sta=8\n" in base)
ok("render: 20MHz HT (ieee80211n=1, no ht_capab/secondary channel)", "ieee80211n=1\n" in base and "ht_capab" not in base and "channel=149" in base)
ok("render: ctrl_interface & driver preserved", "driver=nl80211\n" in base and "ctrl_interface=/data/misc/wifi/hostapd\n" in base)

print("\n[sha manifest]")
for nm, pth in [("original", ORIG), ("candidate", cand), ("restored", restored)]:
    if os.path.exists(pth): print("  %-10s %s  %s" % (nm, sha(open(pth, "rb").read()), pth))

scratch_owner.cleanup()
print("\nRESULT: PASS=%d FAIL=%d" % (len(P), len(F)))
sys.exit(1 if F else 0)
