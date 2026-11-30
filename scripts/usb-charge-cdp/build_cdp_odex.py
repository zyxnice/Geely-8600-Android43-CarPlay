"""Build the fixed H53 OTG CDP policy from the user's original firmware ZIP.

This offline tool only writes a new external output directory. The existing
KC2 CDP implementation owns the state flags, callback cancellation and Binder
call. The OTG DCP entry delegates to that implementation. The separate host
port and overcurrent handlers retain their original instructions.
"""

import argparse
import hashlib
import json
import runpy
import struct
import zipfile
import zlib
from pathlib import Path


REPOSITORY = Path(__file__).resolve().parents[2]
FIRMWARE = "06.03.08600.H53.00060"
APK_MEMBER = "system/app/KC2_popview.apk"
ODEX_MEMBER = "system/app/KC2_popview.odex"
APK_SHA256 = "8a51847502bf5852260e95532561c40317c7b9eb18be3340eebb2533bbcf6eb9"
ODEX_SHA256 = "6c04baa53fb24c88000f6d710335b9295df60deddd9f97715bacebc49685e486"
OWNER = "Lcom/neusoft/optimus/wheeljack/popview/b/av;"
REGISTER_MAP_OFFSET = 0x232AB6
REGISTER_MAP_PREFIX = bytes.fromhex("0401120013000801110a210b210b0b030901090a1212090a")

# Reuse the repository's existing fixed-firmware DEX table reader. Loading the
# module with runpy does not invoke its independent speech patch CLI.
reader_path = REPOSITORY / "scripts/iflytek-button-only/build_button_only_odex.py"
Dex = runpy.run_path(str(reader_path))["Dex"]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_firmware(path):
    """Accept only the exact APK/ODEX pair in the identified H53 firmware."""
    with zipfile.ZipFile(path) as archive:
        members = archive.namelist()
        for name in (APK_MEMBER, ODEX_MEMBER, "system/build.prop"):
            require(members.count(name) == 1, "Missing or duplicate firmware member: " + name)
        properties = dict(
            line.split("=", 1)
            for line in archive.read("system/build.prop").decode("utf-8").splitlines()
            if "=" in line and not line.startswith("#")
        )
        require(properties.get("ro.build.display.id") == FIRMWARE, "Wrong firmware")
        require(properties.get("ro.product.board") == "C3ALFUS", "Wrong board")
        require(properties.get("ro.build.version.sdk") == "18", "Wrong Android API")
        require(digest(archive.read(APK_MEMBER)) == APK_SHA256, "Unexpected original APK")
        original = archive.read(ODEX_MEMBER)
    require(digest(original) == ODEX_SHA256, "Unexpected original ODEX")
    return original


def inspect(original):
    require(digest(original) == ODEX_SHA256, "Only the verified original ODEX is accepted")
    require(original[:8] == b"dey\n036\0", "Wrong ODEX version")
    header = struct.unpack_from("<8I", original, 8)
    (
        dex_offset, dex_length, dependencies, dependencies_length,
        optimization, optimization_length, _, checksum,
    ) = header
    require(40 <= dex_offset < dex_offset + dex_length <= dependencies, "Invalid DEX bounds")
    require(dependencies + dependencies_length <= optimization, "Invalid dependency bounds")
    require(optimization + optimization_length <= len(original), "Invalid optimization bounds")
    require(zlib.adler32(original[dependencies:optimization + optimization_length]) & 0xFFFFFFFF == checksum,
            "Invalid ODEX dependency/optimization checksum")
    dex = Dex(original[dex_offset:dex_offset + dex_length])
    require(zlib.adler32(dex.data[12:]) & 0xFFFFFFFF == dex.u32(8), "Invalid embedded DEX checksum")
    methods = dex.class_methods(OWNER)
    source_offset, source_flags, source_id = methods["a()V"]
    cdp_offset, cdp_flags, cdp_id = methods["b()V"]
    registers, incoming, outgoing, tries, _, units = struct.unpack_from(
        "<4H2I", dex.data, source_offset
    )
    require((registers, incoming, tries) == (4, 1, 1), "Unexpected OTG DCP method layout")
    require(outgoing >= 1 and units == 0x30, "Unexpected OTG DCP instruction size")
    require(source_flags == cdp_flags == 2, "Expected two private instance methods")
    instructions = source_offset + 16
    require(dex.u16(instructions) & 0xFF == 0x1A, "Expected original const-string")
    require(dex.u16(instructions + 4) & 0xFF == 0x22, "Expected original new-instance")
    # Original a(): f=true, status=0. Existing b(): f=false, status=1.
    require(dex.u16(instructions + 0x1A * 2) == 0x1012, "Unexpected original DCP flag")
    require(dex.u16(instructions + 0x26 * 2) == 0x0112, "Unexpected original DCP request")
    require(dex.u16(cdp_offset + 16 + 0x1A * 2) == 0x0012, "Unexpected existing CDP flag")
    require(dex.u16(cdp_offset + 16 + 0x26 * 2) == 0x1112, "Unexpected existing CDP request")
    require(dex.u16(instructions + 0x2A * 2) == 0x000E, "Expected original return at PC 0x2a")
    try_offset = dex_offset + instructions + units * 2
    require(try_offset == 0x131B30, "Unexpected original try table offset")
    require(original[try_offset:try_offset + 8] == bytes.fromhex("1b0000000f000100"),
            "Unexpected original try range or exception handler")
    require(original[REGISTER_MAP_OFFSET:REGISTER_MAP_OFFSET + len(REGISTER_MAP_PREFIX)] == REGISTER_MAP_PREFIX,
            "Unexpected original Dalvik GC register map")
    return dex, header, {
        "source_method_id": source_id,
        "cdp_method_id": cdp_id,
        "code_offset": source_offset,
        "cdp_code_offset": cdp_offset,
        "instruction_offset": dex_offset + instructions,
        "instruction_units": units,
        "registers": registers,
        "try_table_offset": try_offset,
        "gc_register_map_offset": REGISTER_MAP_OFFSET,
        "reachable_gc_points": [
            {"pc": 0, "original_reference_bits": "08", "meaning": "v3 receiver"},
            {"pc": 0x2A, "original_reference_bits": "0b", "meaning": "v0/v1 null, v3 receiver"},
        ],
    }


def patch_bytes(original):
    dex, header, method = inspect(original)
    dex_offset, dex_length = header[:2]
    start = method["instruction_offset"]
    candidate = bytearray(original)
    # Keep both reachable GC points at their original PCs: invoke at 0 and
    # return at 0x2a. Returning at PC 3 would introduce a GC point absent from
    # the original register map. Clear the three locals after b() returns so
    # any references retained by the original return map are valid nulls.
    # b() retains its own RemoteException path. The old try range now covers
    # only nops, and its exception table/handler instructions remain intact.
    words = [0x1070, method["cdp_method_id"], 3, 0x0012, 0x0112, 0x0212]
    words.extend([0] * (0x2A - len(words)))
    candidate[start:start + 0x2A * 2] = struct.pack("<42H", *words)
    checksum = zlib.adler32(candidate[dex_offset + 12:dex_offset + dex_length]) & 0xFFFFFFFF
    struct.pack_into("<I", candidate, dex_offset + 8, checksum)
    allowed = set(range(start, start + 0x2A * 2)) | set(range(dex_offset + 8, dex_offset + 12))
    changes = [index for index, pair in enumerate(zip(original, candidate)) if pair[0] != pair[1]]
    require(len(candidate) == len(original), "ODEX length changed")
    require(changes and set(changes) <= allowed, "Unexpected changes outside the entry and checksum")
    require(candidate[dex_offset + 12:dex_offset + 32] == original[dex_offset + 12:dex_offset + 32],
            "Original optimized DEX identity changed")
    require(candidate[header[2]:] == original[header[2]:], "ODEX dependencies or optimization data changed")
    receipt = {
        "firmware": FIRMWARE,
        "board": "C3ALFUS",
        "api": 18,
        "apk_sha256": APK_SHA256,
        "original_odex_sha256": ODEX_SHA256,
        "candidate_sha256": digest(candidate),
        "bytes": len(candidate),
        "changed_bytes": len(changes),
        "changed_offsets": changes,
        "dex_offset": dex_offset,
        "dex_length": dex_length,
        "method": method,
        "policy": "OTG automatic charging uses the existing CDP path, including charging-only use",
        "runtime_validation": "NOT INSTALLED OR TESTED",
        "limitations": [
            "OTG automatic DCP charging is replaced by CDP for every caller of this private entry",
            "The replacement applies in both USB roles and does not itself request Host mode",
            "Repeated charging events repeat the existing CDP write instead of deduplicating DCP",
            "Initial enumeration, cold starts and sustained CarPlay require vehicle acceptance",
            "Retained optimized register maps require Dalvik loading, execution and GC validation",
            "Original debug source mapping still describes the original method entry",
        ],
    }
    return bytes(candidate), receipt


def build(firmware_path, output):
    output = output.resolve()
    require(not output.is_relative_to(REPOSITORY), "Output must be outside the source repository")
    require(not output.exists(), "Use a new output directory; existing evidence is preserved")
    candidate, receipt = patch_bytes(read_firmware(firmware_path))
    output.mkdir(parents=True)
    name = "KC2_popview-cdp-" + receipt["candidate_sha256"][:12] + ".odex"
    target = output / name
    target.write_bytes(candidate)
    require(digest(target.read_bytes()) == receipt["candidate_sha256"], "Output readback mismatch")
    receipt["candidate_path"] = str(target)
    (output / "candidate-receipt.json").write_text(
        json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    return receipt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--firmware", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    print(json.dumps(build(arguments.firmware, arguments.output), ensure_ascii=False, indent=2))
