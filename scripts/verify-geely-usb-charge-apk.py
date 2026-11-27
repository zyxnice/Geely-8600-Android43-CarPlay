"""Validate the H53 application-side USB candidate against the installed 1.2 APK.

This checks packaging and upgrade identity, not mount behavior or CarPlay on a vehicle.
The public test APK deliberately relies on the existing device's runtime authentication.
"""
import argparse
import hashlib
import json
import re
import runpy
import subprocess
import zipfile
from pathlib import Path


def command(*arguments):
    return subprocess.run([str(value) for value in arguments], check=True,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace").stdout


def verify(apk, baseline, sdk, java):
    tools = sdk / "build-tools/35.0.0"
    badging = command(tools / "aapt2.exe", "dump", "badging", apk)
    old_badging = command(tools / "aapt2.exe", "dump", "badging", baseline)
    pattern = r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'"
    package, code, version = re.search(pattern, badging).groups()
    old_package, old_code, _ = re.search(pattern, old_badging).groups()
    assert package == old_package == "com.shihab.diplay.repair1.geely8600"
    assert int(code) == 35 and int(code) > int(old_code)
    assert version == "1.2.3-USB-TEST"
    assert re.search(r"(?:minSdkVersion|sdkVersion):'18'", badging)
    assert "'armeabi-v7a'" in badging and "DiPlay 1.2 USB修复测试" in badging

    certs = []
    for path in (apk, baseline):
        signature = command(java, "-jar", tools / "lib/apksigner.jar", "verify", "--verbose",
                            "--print-certs", "--min-sdk-version", "18", path)
        assert "Verified using v1 scheme (JAR signing): true" in signature
        certs.append(sorted(re.findall(r"certificate SHA-256 digest: ([a-f0-9]{64})", signature)))
    assert certs[0] and certs[0] == certs[1], "Upgrade signing certificate differs"

    manifest = command(tools / "aapt2.exe", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
    for key, expected in (("GEELY_USB_RUNTIME_RECOVERY", r"(?:=true|0xffffffff)"),
                          ("GEELY_KERNEL_NCM", r"(?:=false|0x0\b)")):
        assert re.search(key + r"[^\n]*\n[^\n]*android:value[^\n]*" + expected, manifest), key

    with zipfile.ZipFile(apk) as current, zipfile.ZipFile(baseline) as old:
        names = current.namelist()
        assert [name for name in names if re.fullmatch(r"classes\d*\.dex", name)] == ["classes.dex"]
        assert current.read("classes.dex").startswith(b"dex\n035\0")
        helper = current.read("assets/geely-usb/helper.dex")
        assert helper.startswith(b"dex\n035\0")
        for entry in ("GeelyUsbChargeHelper", "GeelyUsbChargePolicy", "GeelyUsbChargeMounts",
                      "GeelyUsbChargeStartup", "GeelyUsbChargeCommand", "GeelyUsbRuntimeHelper"):
            assert ("Lcom/shilapi/xcertplay/compat/" + entry + ";").encode() in helper, entry
        assert b"recover-empty" in helper
        assert b"remount,ro,nosuid,nodev,noexec" in helper
        assert b"geely-usb-charge-" in helper and b"size=4k,mode=755,nosuid,nodev,noexec" in helper
        assert not any(name.endswith((".odex", ".apk")) for name in names)
        assert not any("offline-mfi/" in name or name.endswith((".pk8", ".p7b", ".pem", ".key"))
                       for name in names), "Public overlay package must not contain authentication material"
        native = sorted(name for name in names if name.startswith("lib/") and name.endswith(".so"))
        old_native = sorted(name for name in old.namelist() if name.startswith("lib/") and name.endswith(".so"))
        assert native and native == old_native
        assert all(current.read(name) == old.read(name) for name in native), "Native media libraries changed"
    quiet = runpy.run_path(str(Path(__file__).with_name("verify-geely-quiet-apk.py")))
    logging = quiet["inspect_apk"](apk, quiet["MARKERS"])
    assert not logging["logging_output_method_refs"] and not any(logging["diagnostic_markers"].values())
    return {
        "apk": str(apk), "bytes": apk.stat().st_size,
        "sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
        "package": package, "version_code": int(code), "version_name": version,
        "min_sdk": 18, "single_dex035": True, "helper_dex035": True,
        "same_v1_signing_certificate": certs[0], "native_libraries_unchanged": native,
        "authentication": "overlay-only; retain the existing installation data",
        "firmware_payload": False, "main_apk_logging_output_refs": [],
        "scope": "Artifact checks passed; API18 device runtime and vehicle stability remain untested",
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--sdk", type=Path, default=Path("D:/AndroidSDK"))
    parser.add_argument("--java", type=Path, default=Path("D:/java/jdk-21.0.7/bin/java.exe"))
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    result = verify(args.apk, args.baseline, args.sdk, args.java)
    args.report.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
