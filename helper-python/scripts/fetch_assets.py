"""Fetches the helper's fonts (all platforms) and FriBiDi (Windows) into autopost_helper/assets, checking every file
against the SHA-256 in assets.json. A file that does not match is refused and nothing is kept.

    python helper-python/scripts/fetch_assets.py

FriBiDi comes as a conda package whose payload is zstd-compressed: Python 3.14 reads it with its own `compression.zstd`;
older Pythons need the `zstandard` package (pip install zstandard).
"""

from __future__ import annotations

import hashlib
import io
import json
import sys
import tarfile
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "autopost_helper" / "assets"


def _get(url: str) -> bytes:
    with urllib.request.urlopen(url, timeout=180) as response:  # noqa: S310 - fixed https addresses from assets.json
        return response.read()


def _checked(data: bytes, expected: str, what: str) -> bytes:
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected:
        raise SystemExit(f"{what}: SHA-256 is {actual}, expected {expected}. Nothing was kept.")
    return data


def _have(path: Path, expected: str) -> bool:
    return path.exists() and hashlib.sha256(path.read_bytes()).hexdigest() == expected


def _unzstd(data: bytes) -> bytes:
    try:
        from compression import zstd  # Python 3.14+

        return zstd.decompress(data)
    except ImportError:
        import zstandard  # type: ignore[import-not-found]

        return zstandard.ZstdDecompressor().decompressobj().decompress(data)


def fetch(include_fribidi: bool = sys.platform == "win32") -> None:
    manifest_text = (ROOT / "assets.json").read_text(encoding="utf-8")
    manifest = json.loads(manifest_text)
    ASSETS.mkdir(parents=True, exist_ok=True)
    # The helper reads the hashes from its own copy (the shipped runtime has no helper-python folder).
    (ASSETS / "assets.json").write_text(manifest_text, encoding="utf-8")
    commit = manifest["fonts_commit"]
    for font in manifest["fonts"]:
        target = ASSETS / font["file"]
        if _have(target, font["sha256"]):
            continue
        url = f"https://raw.githubusercontent.com/google/fonts/{commit}/" + urllib.parse.quote(font["path"])
        target.write_bytes(_checked(_get(url), font["sha256"], font["path"]))
        print(f"fetched {font['file']}")
    if include_fribidi:
        fb = manifest["fribidi"]
        target = ASSETS / fb["file"]
        if not _have(target, fb["dll_sha256"]):
            package = _checked(_get(fb["url"]), fb["sha256"], fb["url"])
            with zipfile.ZipFile(io.BytesIO(package)) as conda:
                inner = next(n for n in conda.namelist() if n.startswith("pkg-") and n.endswith(".tar.zst"))
                with tarfile.open(fileobj=io.BytesIO(_unzstd(conda.read(inner)))) as tar:
                    member = tar.extractfile(fb["member"])
                    if member is None:
                        raise SystemExit(f"{fb['member']} is not in the package")
                    target.write_bytes(_checked(member.read(), fb["dll_sha256"], fb["member"]))
            print(f"fetched {fb['file']}")


if __name__ == "__main__":
    fetch()
