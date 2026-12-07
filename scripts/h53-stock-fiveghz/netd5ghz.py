#!/usr/bin/env python3
"""Reproducible, reversible netd patch/verify for H53 stock-hotspot persistent 5GHz.

Repoints netd's SoftapController::setSoftap (FUN_0001b494) hostapd.conf base-template pointer from the
hardcoded channel=6/hw_mode=g template to a NEW channel=149/hw_mode=a template placed in the first RX
PT_LOAD's zero tail-gap, and extends that segment's p_filesz/p_memsz to cover it. Nothing else changes:
SSID/PSK/max_num_sta flow (the 3 %s) and every other byte are preserved. The original template bytes are
left intact (merely unreferenced).

Version-locked to the exact original netd (SHA256 0159a695...). Refuses any unknown version / changed
precondition bytes. Does NOT execute ARM, touch the vehicle, or modify the input file.

Usage:
  netd5ghz.py patch   --in ORIG  --out CAND
  netd5ghz.py verify  --in ORIG  --candidate CAND
  netd5ghz.py restore --candidate CAND --out RESTORED   # inverse; must re-equal ORIG sha
"""
import sys, os, struct, hashlib, argparse

ORIG_SHA = "0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454"
CAND_SHA = "8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b"  # the ONE known candidate
SIZE     = 71300

# All patch sites are in the first RX PT_LOAD, where VMA equals file offset (PIE base 0).
OFF_FILESZ = 0x84      # first RX PT_LOAD (ph[2], phdr@0x74) p_filesz
OFF_MEMSZ  = 0x88      # ...p_memsz
OFF_LIT    = 0xb668    # PC-relative literal word consumed by ldr@0xb4ce in FUN_0001b494
OFF_TMPL0  = 0xfe8d    # original base template (left intact)
OFF_NEWT   = 0x104e0   # new template goes in the zero gap (start of unused RX tail)

OLD_FSZ = 0x104e0
NEW_FSZ = 0x1055e      # 0x104e0 + len(NEW_TEMPLATE)=126 ; < RW file start 0x10888 ; same page <0x11000
OLD_LIT = 0x49b7       # 0xfe8d - 0xb4d6  (add r1,pc @0xb4d2 -> pc=0xb4d6)
NEW_LIT = 0x500a       # 0x104e0 - 0xb4d6

ORIG_TEMPLATE = (b"max_num_sta=%s\ninterface=%s\ndriver=nl80211\n"
                 b"ctrl_interface=/data/misc/wifi/hostapd\nssid=%s\n"
                 b"channel=6\nieee80211n=1\nhw_mode=g\n")                      # 123 bytes, no NUL
NEW_TEMPLATE  = (b"max_num_sta=%s\ninterface=%s\ndriver=nl80211\n"
                 b"ctrl_interface=/data/misc/wifi/hostapd\nssid=%s\n"
                 b"channel=149\nieee80211n=1\nhw_mode=a\n\x00")                # 125 + NUL = 126 bytes

assert len(ORIG_TEMPLATE) == 123 and len(NEW_TEMPLATE) == 126
assert OFF_NEWT + len(NEW_TEMPLATE) == NEW_FSZ

CHANGED = [(OFF_FILESZ, 8, "p_filesz+p_memsz"), (OFF_LIT, 4, "template pointer literal"),
           (OFF_NEWT, len(NEW_TEMPLATE), "new 5GHz template")]

def sha(b): return hashlib.sha256(b).hexdigest()
def rd(p):
    with open(p, "rb") as f: return f.read()
def u32(b, o): return struct.unpack_from("<I", b, o)[0]

def require(cond, msg):
    if not cond: sys.exit("REFUSE: " + msg)

def _same_file(a, b):
    """True if a and b resolve to the same real file (direct path, symlink, or hardlink alias)."""
    try:
        if os.path.samefile(a, b):      # handles hardlinks + resolved symlinks when both exist
            return True
    except OSError:
        pass
    try:
        sa, sb = os.lstat(a), os.lstat(b)   # also catch hardlinks via (dev,ino) without following
        if (sa.st_dev, sa.st_ino) == (sb.st_dev, sb.st_ino):
            return True
    except OSError:
        pass
    return False

def safe_write(inp, outp, payload):
    """Write payload to outp without ever clobbering the input or an unknown existing file.
    Root cause of R1: unconditional open(outp,'wb') truncated whatever was at outp, including the
    input itself when in==out / a symlink / a hardlink alias. Guards below:
      - refuse if outp is a symlink or the same real file as inp (no follow, no in-place clobber);
      - if outp exists and already equals payload -> idempotent success, NO write (mtime unchanged);
      - if outp exists and differs -> refuse (preserve the unknown file);
      - otherwise create exclusively (O_EXCL|O_NOFOLLOW)."""
    require(not _same_file(inp, outp), "output is the same file/alias as input (refusing in-place/alias write)")
    if os.path.lexists(outp):
        require(not os.path.islink(outp), "output path is a symlink (refusing to follow/overwrite)")
        with open(outp, "rb") as f: existing = f.read()
        if existing == payload:
            print("  (idempotent: output already equals the intended payload; left unchanged)")
            return
        require(False, "output file already exists and differs; refusing to overwrite an unknown file")
    fd = os.open(outp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0), 0o644)
    with os.fdopen(fd, "wb") as f: f.write(payload)

def check_original(b):
    require(len(b) == SIZE, "unexpected size %d (want %d)" % (len(b), SIZE))
    require(sha(b) == ORIG_SHA, "input SHA256 != known original 0159a695... (unknown version)")
    require(b[OFF_TMPL0:OFF_TMPL0+123] == ORIG_TEMPLATE, "original base template bytes differ")
    require(b[OFF_TMPL0+123] == 0, "expected NUL after original template")
    require(b[0xff09:0xff10] == b"wpa-psk", "expected 'wpa-psk' immediately after template NUL")
    require(u32(b, OFF_LIT) == OLD_LIT, "literal@0xb668 != 0x49b7")
    require(u32(b, OFF_FILESZ) == OLD_FSZ and u32(b, OFF_MEMSZ) == OLD_FSZ, "PT_LOAD filesz/memsz != 0x104e0")
    require(all(x == 0 for x in b[OFF_NEWT:NEW_FSZ]), "target gap [0x104e0,0x1055e) not all zero")

def build_candidate(b):
    out = bytearray(b)
    struct.pack_into("<I", out, OFF_FILESZ, NEW_FSZ)
    struct.pack_into("<I", out, OFF_MEMSZ,  NEW_FSZ)
    struct.pack_into("<I", out, OFF_LIT,    NEW_LIT)
    out[OFF_NEWT:OFF_NEWT+len(NEW_TEMPLATE)] = NEW_TEMPLATE
    return bytes(out)

def diff_ranges(a, b):
    """return list of (start,end) maximal ranges where a,b differ"""
    assert len(a) == len(b)
    r = []
    i = 0
    n = len(a)
    while i < n:
        if a[i] != b[i]:
            j = i
            while j < n and a[j] != b[j]: j += 1
            r.append((i, j))
            i = j
        else: i += 1
    return r

def assert_only_planned_diff(orig, cand):
    rngs = diff_ranges(orig, cand)
    allowed = []
    for off, ln, _ in CHANGED:
        allowed.append((off, off+ln))
    # merge adjacent allowed (filesz+memsz are contiguous already as one 8-byte block)
    for (s, e) in rngs:
        ok = any(s >= a0 and e <= a1 for (a0, a1) in allowed)
        require(ok, "unexpected byte change at [0x%x,0x%x) outside planned regions" % (s, e))
    # and each planned change is actually present & correct
    require(u32(cand, OFF_FILESZ) == NEW_FSZ and u32(cand, OFF_MEMSZ) == NEW_FSZ, "filesz/memsz not updated")
    require(u32(cand, OFF_LIT) == NEW_LIT, "literal not updated to 0x500a")
    require(cand[OFF_NEWT:OFF_NEWT+len(NEW_TEMPLATE)] == NEW_TEMPLATE, "new template bytes wrong")
    require(cand[OFF_TMPL0:OFF_TMPL0+123] == ORIG_TEMPLATE, "original template must stay intact")
    return rngs

def check_candidate(cand):
    require(len(cand) == SIZE, "candidate size %d != %d" % (len(cand), SIZE))
    require(sha(cand) == CAND_SHA, "candidate SHA256 != the one known candidate 8f3d8467... (tampered/foreign)")
    require(u32(cand, OFF_FILESZ) == NEW_FSZ and u32(cand, OFF_MEMSZ) == NEW_FSZ, "candidate filesz/memsz != 0x1055e")
    require(u32(cand, OFF_LIT) == NEW_LIT, "candidate literal != 0x500a")
    require(cand[OFF_NEWT:OFF_NEWT+len(NEW_TEMPLATE)] == NEW_TEMPLATE, "candidate new template bytes wrong")
    require(cand[OFF_TMPL0:OFF_TMPL0+123] == ORIG_TEMPLATE, "candidate original template not intact")

def cmd_patch(a):
    b = rd(a.inp)
    check_original(b)
    cand = build_candidate(b)
    rngs = assert_only_planned_diff(b, cand)
    safe_write(a.inp, a.out, cand)
    print("OK patch")
    print("  orig sha  :", sha(b))
    print("  cand sha  :", sha(cand))
    print("  size      :", len(cand), "(unchanged)")
    print("  diff ranges:", ["0x%x-0x%x" % (s, e) for s, e in rngs])
    print("  filesz/memsz: 0x%x -> 0x%x ; literal: 0x%x -> 0x%x" % (OLD_FSZ, NEW_FSZ, OLD_LIT, NEW_LIT))

def cmd_verify(a):
    b = rd(a.inp)
    check_original(b)
    cand = rd(a.candidate)
    require(len(cand) == len(b), "candidate size changed")
    rngs = assert_only_planned_diff(b, cand)
    # restore (inverse) must reproduce the original exactly
    restored = bytearray(cand)
    struct.pack_into("<I", restored, OFF_FILESZ, OLD_FSZ)
    struct.pack_into("<I", restored, OFF_MEMSZ,  OLD_FSZ)
    struct.pack_into("<I", restored, OFF_LIT,    OLD_LIT)
    restored[OFF_NEWT:NEW_FSZ] = b"\x00" * (NEW_FSZ - OFF_NEWT)
    require(sha(bytes(restored)) == ORIG_SHA, "inverse-restore does not reproduce original SHA")
    print("OK verify")
    print("  diff ranges exactly planned:", ["0x%x-0x%x" % (s, e) for s, e in rngs])
    print("  candidate template @0x104e0:", repr(cand[OFF_NEWT:OFF_NEWT+len(NEW_TEMPLATE)-1].decode()))
    print("  literal@0xb668 = 0x%x ; filesz/memsz = 0x%x" % (u32(cand, OFF_LIT), u32(cand, OFF_FILESZ)))
    print("  original template @0xfe8d intact (channel=6):", b"channel=6\n" in cand[OFF_TMPL0:OFF_TMPL0+123])
    print("  inverse-restore == original SHA: True")

def cmd_restore(a):
    # STRICT contract: only the one known candidate is accepted. Verify exact size/SHA/fields BEFORE
    # reversing, so a candidate tampered anywhere (incl. inside the new template) is rejected, not just
    # code-region damage. (A byte flip anywhere changes CAND_SHA -> rejected here.)
    cand = rd(a.candidate)
    check_candidate(cand)
    restored = bytearray(cand)
    struct.pack_into("<I", restored, OFF_FILESZ, OLD_FSZ)
    struct.pack_into("<I", restored, OFF_MEMSZ,  OLD_FSZ)
    struct.pack_into("<I", restored, OFF_LIT,    OLD_LIT)
    restored[OFF_NEWT:NEW_FSZ] = b"\x00" * (NEW_FSZ - OFF_NEWT)
    require(sha(bytes(restored)) == ORIG_SHA, "inverse of the known candidate did not reproduce original SHA")
    safe_write(a.candidate, a.out, bytes(restored))
    print("OK restore -> original SHA", ORIG_SHA)

def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("patch")
    p.add_argument("--in", dest="inp", required=True)
    p.add_argument("--out", required=True)
    v = sub.add_parser("verify")
    v.add_argument("--in", dest="inp", required=True)
    v.add_argument("--candidate", required=True)
    r = sub.add_parser("restore")
    r.add_argument("--candidate", required=True)
    r.add_argument("--out", required=True)
    a = ap.parse_args()
    {"patch": cmd_patch, "verify": cmd_verify, "restore": cmd_restore}[a.cmd](a)

if __name__ == "__main__":
    main()
