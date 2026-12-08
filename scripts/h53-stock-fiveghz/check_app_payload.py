"""Bind the API18 helper's immutable hashes to the packaged shell assets."""
import argparse
import hashlib
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
JAVA = ROOT / "shared/src/main/java/com/shilapi/xcertplay/compat/GeelyStockHotspotAssets.java"
ASSETS = ROOT / "shared/src/main/assets/geely-stock-hotspot"
NAMES = {"SCRIPT": "maintenance.sh", "SHIM": "legacy-shim.sh", "WRAPPER": "hook-wrapper.sh"}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--update", action="store_true", help="Explicitly refresh reviewed source hash constants")
    args = parser.parse_args()
    original = JAVA.read_text(encoding="utf-8")
    updated = original
    for symbol, filename in NAMES.items():
        digest = hashlib.sha256((ASSETS / filename).read_bytes()).hexdigest()
        pattern = rf'(static final String {symbol} = ")[a-f0-9]{{64}}(";)'
        updated, count = re.subn(pattern, rf"\g<1>{digest}\g<2>", updated)
        if count != 1:
            raise SystemExit(f"Invalid immutable hash declaration: {symbol}")
    if updated != original:
        if not args.update:
            raise SystemExit("Payload hashes differ; review changes and run --update before building")
        JAVA.write_text(updated, encoding="utf-8", newline="\n")
    print("PASS: all three packaged payload hashes match API18 helper constants")


if __name__ == "__main__":
    main()
