"""Independent APK gate for the unattended-forensics component (ADR-0016).

Compares a candidate APK with a baseline APK (the build it must not disturb) and checks only what the
forensics component is allowed to change. It does NOT replace or loosen any existing gate
(verify-geely-usb-apk.ps1, verify-geely-usb-charge-apk.py, ...): run those as before.

Checks (pure Python, no SDK tools, Windows/macOS/Linux):
  1. Every native library in the baseline (the protected media/USB/hotspot/i2c libraries, e.g. 4 modules
     x 4 ABIs = 16) and every baseline asset (assets/geely-usb/helper.dex and any authentication assets the
     baseline carries) are present and byte-identical (SHA-256).
  2. Entries that exist only in the candidate are exactly the declared additions:
     lib/<abi>/libdiplay_forensics.so and lib/<abi>/libdiplay_capture.so for each baseline ABI and
     assets/geely-forensics/helper.dex.
     No baseline entry outside META-INF/ may disappear.
  3. Each forensics library (per ABI): ELF machine matches the ABI directory; exports exactly its one
     declared JNI entry point; DT_NEEDED limited to libc/libdl/libm; every imported symbol is on that
     library's allow-list (fortified symbols only where the protected libraries already import them on
     the car; the app-loaded TCP_INFO library only classic socket calls).
  4. assets/geely-forensics/helper.dex is DEX 035 and defines only the GeelyForensics{Helper,Capture,
     Policy,Snapshot} classes (and their nested classes); geely-usb/helper.dex defines none of them.

Exit status 0 = pass. A JSON report is printed (and written with --report).
"""
import argparse
import hashlib
import json
import re
import struct
import sys
import zipfile

ABI_MACHINE = {"armeabi-v7a": 40, "arm64-v8a": 183, "x86": 3, "x86_64": 62}
FORENSICS_LIBRARY = "libdiplay_forensics.so"   # app process: TCP_INFO
CAPTURE_LIBRARY = "libdiplay_capture.so"       # root capture helper only
FORENSICS_DEX = "assets/geely-forensics/helper.dex"
USB_DEX = "assets/geely-usb/helper.dex"
EXPORTS = {
    FORENSICS_LIBRARY: {"Java_com_shilapi_xcertplay_forensics_TcpInfoNative_nativeSample"},
    CAPTURE_LIBRARY: {"Java_com_shilapi_xcertplay_compat_GeelyForensicsCapture_nativeRun"},
}
NEEDED = {"libc.so", "libdl.so", "libm.so"}
# Fortified/runtime symbols: only those the protected libraries already import on the H53 build.
RUNTIME_ALLOW = {
    "__cxa_atexit", "__cxa_finalize", "__errno", "__stack_chk_fail", "__stack_chk_guard",
    "__memcpy_chk", "__memset_chk", "__strlen_chk", "__vsnprintf_chk", "__open_2",
    "memcmp", "memcpy", "memset", "memmove", "strlen",
}
# The app-loaded TCP_INFO library: only classic socket calls (a load failure would also lose TCP_INFO).
IMPORT_ALLOW = RUNTIME_ALLOW | {"close", "dup", "getpeername", "getsockname", "getsockopt"}
# The root-only capture library (a load failure only affects capture, reported as capture START_FAILED).
# The *at calls are believed present in API-18 bionic but are NOT yet verified on the car: first on-car run.
CAPTURE_IMPORT_ALLOW = RUNTIME_ALLOW | {
    "bind", "clock_gettime", "close", "fchown", "fcntl", "fstat", "ftruncate", "getegid", "geteuid", "getgid",
    "getpid", "getsockopt", "gettimeofday", "getuid", "if_nametoindex", "open", "openat", "poll", "pread", "pwrite",
    "recv", "recvfrom", "recvmsg", "setgroups", "setresgid", "setresuid", "setsockopt", "setuid", "socket", "unlinkat", "write",
}
LIBRARY_IMPORTS = {FORENSICS_LIBRARY: IMPORT_ALLOW, CAPTURE_LIBRARY: CAPTURE_IMPORT_ALLOW}
DEX_CLASS = re.compile(r"Lcom/shilapi/xcertplay/compat/GeelyForensics(Helper|Capture|Policy|Snapshot)(\$[A-Za-z0-9_$]+)?;")


class GateError(Exception):
    pass


def sha256(data):
    return hashlib.sha256(data).hexdigest()


# ---- ELF ---------------------------------------------------------------------------------------
def elf_symbols(data):
    """Returns (machine, exported_functions, imported_symbols, needed) from the dynamic tables."""
    if data[:4] != b"\x7fELF" or data[5] != 1:
        raise GateError("not a little-endian ELF")
    is64 = data[4] == 2
    machine = struct.unpack_from("<H", data, 18)[0]
    if is64:
        shoff, = struct.unpack_from("<Q", data, 0x28)
        shentsize, shnum = struct.unpack_from("<HH", data, 0x3A)
    else:
        shoff, = struct.unpack_from("<I", data, 0x20)
        shentsize, shnum = struct.unpack_from("<HH", data, 0x2E)
    sections = []
    for index in range(shnum):
        base = shoff + index * shentsize
        if is64:
            name, kind, _, _, offset, size, link, _, _, entsize = struct.unpack_from("<IIQQQQIIQQ", data, base)
        else:
            name, kind, _, _, offset, size, link, _, _, entsize = struct.unpack_from("<IIIIIIIIII", data, base)
        sections.append((kind, offset, size, link, entsize))
    dynsym = next((s for s in sections if s[0] == 11), None)  # SHT_DYNSYM
    dynamic = next((s for s in sections if s[0] == 6), None)  # SHT_DYNAMIC
    if dynsym is None:
        raise GateError("no .dynsym")
    strtab = sections[dynsym[3]]

    def text(offset):
        start = strtab[1] + offset
        return data[start:data.index(b"\0", start)].decode("ascii")

    exported, imported = set(), set()
    count = dynsym[2] // dynsym[4]
    for index in range(1, count):
        base = dynsym[1] + index * dynsym[4]
        if is64:
            name, info, _, shndx, _, _ = struct.unpack_from("<IBBHQQ", data, base)
        else:
            name, _, _, info, _, shndx = struct.unpack_from("<IIIBBH", data, base)
        symbol = text(name)
        bind, kind = info >> 4, info & 0xF
        if shndx == 0:
            if symbol:
                imported.add(symbol)
        elif bind in (1, 2) and kind == 2:  # GLOBAL/WEAK FUNC
            exported.add(symbol)
    needed = set()
    if dynamic is not None:
        dynstr = sections[dynamic[3]]
        step = 16 if is64 else 8
        for offset in range(dynamic[1], dynamic[1] + dynamic[2], step):
            tag, value = struct.unpack_from("<qQ" if is64 else "<iI", data, offset)
            if tag == 0:
                break
            if tag == 1:  # DT_NEEDED
                start = dynstr[1] + value
                needed.add(data[start:data.index(b"\0", start)].decode("ascii"))
    return machine, exported, imported, needed


def check_library(abi, data, allow=None, library=FORENSICS_LIBRARY):
    allow = LIBRARY_IMPORTS[library] if allow is None else allow
    machine, exported, imported, needed = elf_symbols(data)
    problems = []
    if ABI_MACHINE.get(abi) != machine:
        problems.append(f"machine {machine} does not match {abi}")
    if exported != EXPORTS[library]:
        problems.append(f"exports {sorted(exported)} != {sorted(EXPORTS[library])}")
    unexpected = sorted(name.split("@")[0] for name in imported if name.split("@")[0] not in allow)
    if unexpected:
        problems.append(f"imports outside the API-18 allow-list: {unexpected}")
    if not needed <= NEEDED:
        problems.append(f"DT_NEEDED {sorted(needed - NEEDED)} not allowed")
    return problems, {"imports": sorted(imported), "needed": sorted(needed), "sha256": sha256(data)}


# ---- DEX ---------------------------------------------------------------------------------------
def uleb128(data, offset):
    result = shift = 0
    while True:
        byte = data[offset]
        offset += 1
        result |= (byte & 0x7F) << shift
        if byte < 0x80:
            return result, offset
        shift += 7


def dex_classes(data):
    if data[:8] != b"dex\n035\0":
        raise GateError("not DEX 035")
    string_ids_off, = struct.unpack_from("<I", data, 0x3C)
    type_ids_off, = struct.unpack_from("<I", data, 0x44)
    class_defs_size, class_defs_off = struct.unpack_from("<II", data, 0x60)

    def string(index):
        data_off, = struct.unpack_from("<I", data, string_ids_off + 4 * index)
        _, start = uleb128(data, data_off)
        return data[start:data.index(b"\0", start)].decode("utf-8", "replace")

    classes = []
    for index in range(class_defs_size):
        type_index, = struct.unpack_from("<I", data, class_defs_off + 32 * index)
        descriptor_index, = struct.unpack_from("<I", data, type_ids_off + 4 * type_index)
        classes.append(string(descriptor_index))
    return classes


# ---- gate --------------------------------------------------------------------------------------
def verify(apk_path, baseline_path, allow=None):
    report = {"protected": [], "additions": [], "libraries": {}, "problems": []}
    problems = report["problems"]
    with zipfile.ZipFile(apk_path) as apk, zipfile.ZipFile(baseline_path) as base:
        names, base_names = set(apk.namelist()), set(base.namelist())
        # Every baseline native library and EVERY baseline asset (geely-usb/helper.dex, authentication assets
        # when the baseline carries them, ...) must be byte-identical.
        protected = sorted(name for name in base_names
                           if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name) or (name.startswith("assets/") and not name.endswith("/")))
        abis = sorted({name.split("/")[1] for name in base_names if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name)})
        if not protected:
            problems.append("baseline contains no native library or geely-usb helper: wrong baseline?")
        for name in protected:
            if name not in names:
                problems.append(f"protected entry missing: {name}")
                continue
            old, new = sha256(base.read(name)), sha256(apk.read(name))
            report["protected"].append({"entry": name, "sha256": new, "identical": old == new})
            if old != new:
                problems.append(f"protected entry changed: {name} {old} -> {new}")

        declared = {f"lib/{abi}/{library}" for abi in abis for library in (FORENSICS_LIBRARY, CAPTURE_LIBRARY)} | {FORENSICS_DEX}
        added = sorted(names - base_names)
        report["additions"] = added
        for name in added:
            if name not in declared:
                problems.append(f"undeclared new entry: {name}")
        for name in sorted(declared - names):
            problems.append(f"declared addition missing: {name}")
        for name in sorted(base_names - names):
            if not name.startswith("META-INF/"):
                problems.append(f"baseline entry removed: {name}")

        for abi in abis:
            for library in (FORENSICS_LIBRARY, CAPTURE_LIBRARY):
                entry = f"lib/{abi}/{library}"
                if entry in names:
                    try:
                        library_problems, detail = check_library(abi, apk.read(entry), allow.get(library) if allow else None, library)
                    except (GateError, struct.error, ValueError, IndexError) as failure:
                        library_problems, detail = [f"unreadable ELF: {failure}"], {}
                    report["libraries"][f"{abi}/{library}"] = detail
                    problems.extend(f"{entry}: {problem}" for problem in library_problems)

        if FORENSICS_DEX in names:
            try:
                classes = dex_classes(apk.read(FORENSICS_DEX))
                report["forensicsDexClasses"] = classes
                foreign = [name for name in classes if not DEX_CLASS.fullmatch(name)]
                if foreign:
                    problems.append(f"{FORENSICS_DEX}: classes outside the forensics helper: {foreign}")
                for required in ("Helper", "Capture", "Policy", "Snapshot"):
                    if f"Lcom/shilapi/xcertplay/compat/GeelyForensics{required};" not in classes:
                        problems.append(f"{FORENSICS_DEX}: missing GeelyForensics{required}")
            except (GateError, struct.error, ValueError, IndexError) as failure:
                problems.append(f"{FORENSICS_DEX}: {failure}")
        if USB_DEX in names:
            try:
                leaked = [name for name in dex_classes(apk.read(USB_DEX)) if "GeelyForensics" in name]
                if leaked:
                    problems.append(f"{USB_DEX}: contains forensics classes {leaked}")
            except (GateError, struct.error, ValueError, IndexError) as failure:
                problems.append(f"{USB_DEX}: {failure}")
    report["protectedCount"] = len(report["protected"])
    report["pass"] = not problems
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--apk", required=True, help="candidate APK")
    parser.add_argument("--baseline-apk", required=True, help="APK whose libraries/helper must stay byte-identical")
    parser.add_argument("--expect-protected", type=int, default=None,
                        help="exact number of protected entries expected (16 .so + every baseline asset)")
    parser.add_argument("--report", help="write the JSON report here")
    arguments = parser.parse_args(argv)
    report = verify(arguments.apk, arguments.baseline_apk)
    if arguments.expect_protected is not None and report["protectedCount"] != arguments.expect_protected:
        report["problems"].append(f"protected entries {report['protectedCount']} != expected {arguments.expect_protected}")
        report["pass"] = False
    text = json.dumps(report, indent=2, ensure_ascii=False)
    if arguments.report:
        with open(arguments.report, "w", encoding="utf-8") as output:
            output.write(text + "\n")
    print(text)
    return 0 if report["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
