#!/usr/bin/env python3
"""Verify a signed Android APK and write the GitHub Releases update manifest."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
from datetime import datetime, timezone
from pathlib import Path


def build_tools_info(directory, apk):
    aapt = directory / ("aapt.exe" if os.name == "nt" else "aapt")
    apksigner = directory / ("apksigner.bat" if os.name == "nt" else "apksigner")
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True, encoding="utf-8")
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not package or package[1] != "dev.afina.core" or "application-debuggable" in badging:
        raise SystemExit("Expected a non-debuggable dev.afina.core APK.")
    signature = subprocess.check_output(
        [apksigner, "verify", "--print-certs", apk], text=True, encoding="utf-8"
    )
    hashes = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", signature, re.M)
    if len(hashes) != 1:
        raise SystemExit("Expected exactly one APK signing certificate.")
    return package[1], int(package[2]), package[3], hashes[0]


def compare_manifests(previous, current):
    with previous.open(encoding="utf-8") as file:
        old = json.load(file)["server"]
    with current.open(encoding="utf-8") as file:
        new = json.load(file)["server"]
    if new["versionCode"] <= old["versionCode"]:
        raise SystemExit("versionCode must increase compared with the latest release.")
    if new["certificateSha256"] != old["certificateSha256"]:
        raise SystemExit("Signing certificate changed. Use the existing Afina release key.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--build-tools", type=Path)
    parser.add_argument("--repository")
    parser.add_argument("--tag")
    parser.add_argument("--notes", default="")
    parser.add_argument("--output", type=Path, default=Path("dist"))
    parser.add_argument("--compare", nargs=2, type=Path, metavar=("PREVIOUS", "CURRENT"))
    args = parser.parse_args()
    if args.compare:
        compare_manifests(*args.compare)
        return
    if not all((args.apk, args.build_tools, args.repository, args.tag)):
        parser.error("--apk, --build-tools, --repository and --tag are required")
    if not re.fullmatch(r"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+", args.repository):
        parser.error("--repository must be owner/repository")
    package, version_code, version_name, cert = build_tools_info(args.build_tools, args.apk)
    if not re.fullmatch(r"v\d+\.\d+\.\d+", args.tag) or args.tag != f"v{version_name}":
        raise SystemExit("Git tag must match the APK versionName, for example v3.8.0.")

    args.output.mkdir(parents=True, exist_ok=True)
    asset = args.output / f"AfinaCore-{version_name}.apk"
    shutil.copyfile(args.apk, asset)
    with asset.open("rb") as file:
        sha256 = hashlib.file_digest(file, "sha256").hexdigest()
    manifest = {
        "schema": 1,
        "updatedAt": datetime.now(timezone.utc).isoformat(),
        "server": {
            "package": package,
            "versionCode": version_code,
            "versionName": version_name,
            "url": f"https://github.com/{args.repository}/releases/download/{args.tag}/{asset.name}",
            "sha256": sha256,
            "size": asset.stat().st_size,
            "certificateSha256": cert,
            "notes": args.notes,
        },
    }
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
