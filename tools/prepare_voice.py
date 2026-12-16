#!/usr/bin/env python3
"""Prepare pinned third-party speech assets for Gradle's -PofflineVoice build."""
from hashlib import sha256
from pathlib import Path
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory


CACHE = Path(__file__).resolve().parents[1] / ".gradle" / "speech-cache"
RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
MODEL = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"


def digest(path):
    with path.open("rb") as source:
        result = sha256()
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            result.update(chunk)
        return result.hexdigest()


def fetch(filename, asset, checksum):
    destination = CACHE / filename
    if destination.is_file() and digest(destination) == checksum:
        return destination
    with TemporaryDirectory(dir=CACHE) as temp:
        download = Path(temp) / filename
        subprocess.run(["curl", "--fail", "--location", "--proto", "=https", "--retry", "3",
                        "--output", str(download), RELEASE + asset], check=True)
        if digest(download) != checksum:
            raise SystemExit(f"SHA-256 verification failed for {asset}")
        download.replace(destination)
    return destination


def main():
    CACHE.mkdir(parents=True, exist_ok=True)
    fetch("sherpa.aar", "v2.0.3/sherpa-onnx-static-link-onnxruntime-2.0.3.aar",
          "7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4")
    archive = fetch("sensevoice.tar.bz2", f"asr-models/{MODEL}.tar.bz2",
                    "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63")
    output = CACHE / "assets" / "sensevoice"
    names = ("tokens.txt", "model.int8.onnx")
    with TemporaryDirectory(dir=CACHE) as temp, tarfile.open(archive, "r|bz2") as package:
        staging = Path(temp)
        for member in package:
            name = Path(member.name).name
            if name in names and member.name == f"{MODEL}/{name}" and member.isfile():
                with package.extractfile(member) as source, (staging / name).open("wb") as dest:
                    shutil.copyfileobj(source, dest)
        if not all((staging / name).is_file() for name in names):
            raise SystemExit("The speech package is missing its model or token vocabulary.")
        output.mkdir(parents=True, exist_ok=True)
        for name in names:
            (staging / name).replace(output / name)
            print(name, digest(output / name))


if __name__ == "__main__":
    main()
