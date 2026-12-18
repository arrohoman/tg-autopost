"""Builds the Python runtime the app ships: the embeddable Python with the pinned libraries and autopost_helper.

    python helper-python/scripts/build_embedded.py [--out helper-python/build/runtime]

Windows x64 only (it is what the MSI ships). Every download is checked against a pinned SHA-256, and every library is
installed with --require-hashes from requirements.txt, so a changed file on a server is refused, not installed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

PYTHON_VERSION = "3.12.10"
EMBED_URL = f"https://www.python.org/ftp/python/{PYTHON_VERSION}/python-{PYTHON_VERSION}-embed-amd64.zip"
# Checked against the release signature (.asc, Steve Dower, key 7ED10B6531D7C8E1BC296021FC624643487034E5) on 2026-12-18.
EMBED_SHA256 = "4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3"

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent


def download(url: str, expected_sha256: str, target: Path) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(url, timeout=120) as response:  # noqa: S310 - a fixed https address
        data = response.read()
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected_sha256:
        raise SystemExit(f"{url}: SHA-256 is {actual}, expected {expected_sha256}. Nothing was installed.")
    target.write_bytes(data)


def build(out: Path) -> Path:
    if out.exists():
        shutil.rmtree(out)
    python_dir = out / "python"
    archive = out / "python-embed.zip"
    download(EMBED_URL, EMBED_SHA256, archive)
    with zipfile.ZipFile(archive) as zf:
        zf.extractall(python_dir)
    archive.unlink()

    site_packages = python_dir / "Lib" / "site-packages"
    site_packages.mkdir(parents=True)
    # The embeddable Python ignores PYTHONPATH and reads this file instead. "import site" turns site-packages on.
    (python_dir / "python312._pth").write_text("python312.zip\n.\nLib\\site-packages\nimport site\n", encoding="utf-8")

    subprocess.run(
        [
            sys.executable, "-m", "pip", "install", "--quiet", "--target", str(site_packages), "--no-deps", "--require-hashes",
            "--only-binary=:all:", "--platform", "win_amd64", "--python-version", "3.12", "--implementation", "cp", "--abi", "cp312",
            "-r", str(ROOT / "requirements.txt"),
        ],
        check=True,
    )
    # Fonts and FriBiDi, each checked by SHA-256, travel inside the package (autopost_helper/assets).
    sys.path.insert(0, str(HERE))
    import fetch_assets

    fetch_assets.fetch(include_fribidi=True)
    shutil.copytree(ROOT / "autopost_helper", site_packages / "autopost_helper", ignore=shutil.ignore_patterns("__pycache__"))
    return python_dir / "python.exe"


def smoke_test(python: Path) -> None:
    subprocess.run([str(python), "-c", "import requests, bs4, lxml.etree, feedparser, autopost_helper"], check=True)
    # Complex-script layout must work in the shipped runtime, not only on a developer's PC.
    check = "from autopost_helper import render; assert render.has_text_layout(), 'no libraqm/FriBiDi'"
    subprocess.run([str(python), "-c", check], check=True)
    ask = json.dumps({"id": "1", "job": "ping"}) + "\n" + json.dumps({"id": "2", "job": "shutdown"}) + "\n"
    done = subprocess.run([str(python), "-m", "autopost_helper"], input=ask, capture_output=True, text=True, check=True, timeout=60)
    reply = json.loads(done.stdout.splitlines()[0])
    if not reply.get("ok") or reply["result"]["python"] != PYTHON_VERSION:
        raise SystemExit(f"the embedded helper did not answer ping as expected: {done.stdout!r}")
    print(f"embedded helper answers ping: {reply['result']}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=ROOT / "build" / "runtime")
    args = parser.parse_args()
    if sys.platform != "win32":
        raise SystemExit("The embedded runtime is built on Windows (it is what the MSI ships).")
    python = build(args.out.resolve())
    smoke_test(python)
    print(f"built {python.parent}")


if __name__ == "__main__":
    main()
