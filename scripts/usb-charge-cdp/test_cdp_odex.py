"""Offline regression checks against the actual fixed-firmware ODEX instructions."""

import argparse
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

import build_cdp_odex as builder


class CdpOdexTest(unittest.TestCase):
    firmware_path = None

    @classmethod
    def setUpClass(cls):
        cls.original = builder.read_firmware(cls.firmware_path)
        cls.dex, cls.header, cls.method = builder.inspect(cls.original)
        cls.candidate, cls.receipt = builder.patch_bytes(cls.original)

    def test_original_requests_dcp_while_cdp_entry_already_exists(self):
        source = self.method["instruction_offset"]
        cdp = self.header[0] + self.method["cdp_code_offset"] + 16
        self.assertEqual(struct.unpack_from("<H", self.original, source + 0x26 * 2)[0], 0x0112)
        self.assertEqual(struct.unpack_from("<H", self.original, cdp + 0x26 * 2)[0], 0x1112)

    def test_candidate_reuses_original_gc_safe_instruction_positions(self):
        words = struct.unpack_from("<43H", self.candidate, self.method["instruction_offset"])
        self.assertEqual(words[:3], (0x1070, self.method["cdp_method_id"], 3))
        self.assertEqual(self.dex.methods[words[1]], (builder.OWNER, "b()V"))
        # Dalvik treats invoke AND return as GC points. PC 3 was not an original
        # instruction boundary and must not acquire a new return/goto GC point.
        self.assertEqual(words[3:6], (0x0012, 0x0112, 0x0212))
        self.assertEqual(words[6:42], (0,) * 36)
        self.assertEqual(words[42], 0x000E)

    def test_existing_cdp_flag_and_request_remain_consistent(self):
        start = self.header[0] + self.method["cdp_code_offset"] + 16
        self.assertEqual(struct.unpack_from("<H", self.candidate, start + 0x1A * 2)[0], 0x0012)
        self.assertEqual(struct.unpack_from("<H", self.candidate, start + 0x26 * 2)[0], 0x1112)

    def test_entire_other_firmware_and_original_exception_region_are_unchanged(self):
        start = self.method["instruction_offset"]
        checksum = self.header[0] + 8
        allowed = set(range(start, start + 0x2A * 2)) | set(range(checksum, checksum + 4))
        actual = {index for index, pair in enumerate(zip(self.original, self.candidate)) if pair[0] != pair[1]}
        self.assertLessEqual(actual, allowed)
        self.assertEqual(self.original[start + 0x2A * 2:], self.candidate[start + 0x2A * 2:])
        self.assertEqual(self.original[self.header[2]:], self.candidate[self.header[2]:])

    def test_embedded_checksum_and_optimized_identity(self):
        start, length = self.header[:2]
        actual = zlib.adler32(self.candidate[start + 12:start + length]) & 0xFFFFFFFF
        self.assertEqual(struct.unpack_from("<I", self.candidate, start + 8)[0], actual)
        self.assertEqual(self.candidate[start + 12:start + 32], self.original[start + 12:start + 32])

    def test_original_gc_maps_and_exception_metadata_are_preserved(self):
        start = builder.REGISTER_MAP_OFFSET
        prefix = builder.REGISTER_MAP_PREFIX
        self.assertEqual(self.candidate[start:start + len(prefix)], prefix)
        start = self.method["try_table_offset"]
        self.assertEqual(self.candidate[start:start + 8], bytes.fromhex("1b0000000f000100"))
        maps = self.method["reachable_gc_points"]
        self.assertEqual([(entry["pc"], entry["original_reference_bits"]) for entry in maps],
                         [(0, "08"), (42, "0b")])

    def test_modified_or_previously_patched_input_is_rejected(self):
        for source in (self.candidate, self.original[:-1] + bytes([self.original[-1] ^ 1])):
            with self.assertRaisesRegex(ValueError, "verified original"):
                builder.patch_bytes(source)

    def test_build_reads_back_output_and_refuses_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "candidate"
            builder.build(self.firmware_path, output)
            artifact = next(output.glob("*.odex"))
            self.assertEqual(artifact.read_bytes(), self.candidate)
            with self.assertRaisesRegex(ValueError, "existing evidence"):
                builder.build(self.firmware_path, output)

    def test_source_repository_output_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "outside the source repository"):
            builder.build(self.firmware_path, builder.REPOSITORY / "build/forbidden-firmware-output")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--firmware", type=Path, required=True)
    arguments, remaining = parser.parse_known_args()
    CdpOdexTest.firmware_path = arguments.firmware
    unittest.main(argv=[__file__, *remaining])
