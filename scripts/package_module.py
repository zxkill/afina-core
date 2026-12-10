"""Sign a built Afina module and produce its catalog artifacts."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from cryptography.hazmat.primitives.serialization import load_pem_private_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("module", type=Path)
    parser.add_argument("--key", type=Path, required=True)
    args = parser.parse_args()
    manifest = json.loads((args.module / "manifest.json").read_text(encoding="utf-8"))
    dex = (args.module / "build/dex/classes.dex").read_bytes()
    if not dex.startswith(b"dex\n") or len(dex) > 4_000_000:
        raise SystemExit("Expected a single Android DEX file of at most 4 MB.")
    if manifest.get("type") != "dex" or manifest.get("sdkVersion") != 1 or not manifest.get("official"):
        raise SystemExit("Expected official SDK v1 module metadata.")
    passphrase = os.getenv("AFINA_MODULE_KEY_PASSWORD")
    key = load_pem_private_key(args.key.read_bytes(), passphrase.encode() if passphrase else None)
    if not isinstance(key, Ed25519PrivateKey):
        raise SystemExit("The catalog signing key must be Ed25519.")
    manifest["dexSha256"] = sha256(dex)
    raw = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    signature = base64.b64encode(key.sign(raw)) + b"\n"
    output = args.module / "build/release"
    output.mkdir(parents=True, exist_ok=True)
    (output / "manifest.json").write_bytes(raw)
    (output / "manifest.sig").write_bytes(signature)
    package = output / "module.zip"
    with ZipFile(package, "w") as archive:
        for name, data in [("manifest.json", raw), ("manifest.sig", signature), ("classes.dex", dex)]:
            archive.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)
    print(f"{manifest['id']} {manifest['version']}  sha256={sha256(package.read_bytes())}")


if __name__ == "__main__":
    main()
