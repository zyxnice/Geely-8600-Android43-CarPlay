"""Run the shipping Java transform against an explicitly supplied, read-only OEM input.

The OEM file stays outside the repository. Only temporary Java classes are generated;
the input is never written and no transformed OEM executable is retained.
"""
import argparse
import hashlib
from pathlib import Path
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[2]
SOURCE = REPO / "shared/src/main/java/com/shilapi/xcertplay/compat/GeelyStockHotspotPatch.java"
ORIGINAL = "0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454"
PROBE = r'''
import com.shilapi.xcertplay.compat.GeelyStockHotspotPatch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

public final class PatchProbe {
    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        byte[] original = Files.readAllBytes(Paths.get(args[0]));
        byte[] untouched = original.clone();
        byte[] candidate = GeelyStockHotspotPatch.transform(original, true);
        require(Arrays.equals(original, untouched), "input_mutated");
        require(GeelyStockHotspotPatch.FIVE_GHZ.equals(GeelyStockHotspotPatch.digest(candidate)), "candidate");
        int changed = 0;
        for (int i = 0; i < original.length; i++) {
            if (original[i] != candidate[i]) changed++;
        }
        require(changed == 131, "difference_count");
        require(Arrays.equals(original, GeelyStockHotspotPatch.transform(candidate, false)), "reverse");
        require(Arrays.equals(candidate, GeelyStockHotspotPatch.transform(candidate, true)), "candidate_idempotence");
        require(Arrays.equals(original, GeelyStockHotspotPatch.transform(original, false)), "original_idempotence");
        candidate[100] ^= 1;
        byte[] corrupt = candidate.clone();
        try {
            GeelyStockHotspotPatch.transform(candidate, false);
            throw new AssertionError("corrupt_accepted");
        } catch (IOException expected) {
            require(Arrays.equals(candidate, corrupt), "corrupt_input_mutated");
        }
        System.out.println("PASS: shipping Java known SHA / 131-byte diff / exact reverse / both idempotent / input immutable / corrupt refused");
    }
}
'''


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--original", required=True, type=Path, help="Known OEM netd outside the repository")
    parser.add_argument("--javac", default="javac")
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    original = args.original.resolve(strict=True)
    if REPO == original or REPO in original.parents:
        raise SystemExit("OEM evidence must remain outside the repository")
    before = original.read_bytes()
    if len(before) != 71300 or hashlib.sha256(before).hexdigest() != ORIGINAL:
        raise SystemExit("Unknown OEM input")
    with tempfile.TemporaryDirectory(prefix="h53-stockapp-java-patch-") as directory:
        work = Path(directory)
        probe = work / "PatchProbe.java"
        probe.write_text(PROBE, encoding="utf-8", newline="\n")
        subprocess.run([args.javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
                        "-d", str(work), str(SOURCE), str(probe)], check=True)
        subprocess.run([args.java, "-cp", str(work), "PatchProbe", str(original)], check=True)
    if original.read_bytes() != before:
        raise SystemExit("Read-only input changed during verification")


if __name__ == "__main__":
    main()
