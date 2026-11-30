#!/usr/bin/env python
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Nikolas Charalambidis
"""Acquire the pinned CLI for the pre-commit framework; never execute unverified bytes."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

CENTRAL_URL = "https://repo.maven.apache.org/maven2/dev/nichar/facepalm-maven-plugin"


def cache_directory(version):
    home = os.environ.get("PRE_COMMIT_HOME")
    if not home:
        home = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache") / "pre-commit"
    return Path(home) / "facepalm" / version


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(65536), b""):
            result.update(block)
    return result.hexdigest()


def checksum(text):
    value = text.strip()
    if not re.fullmatch(r"[a-fA-F0-9]{64}", value):
        raise ValueError("invalid SHA-256 checksum")
    return value.lower()


def download(url, destination, base_url):
    # No credentials, custom mirrors or unencrypted redirects. Trust the system TLS roots.
    class HTTPSOnly(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, request, fp, code, msg, headers, newurl):
            if not newurl.startswith(base_url + "/"):
                raise ValueError("unexpected download redirect")
            return super().redirect_request(request, fp, code, msg, headers, newurl)

    with urllib.request.build_opener(HTTPSOnly()).open(url, timeout=30) as response:
        with destination.open("wb") as stream:
            shutil.copyfileobj(response, stream)


def cli_jar(version):
    cache = cache_directory(version)
    name = f"facepalm-maven-plugin-{version}-cli.jar"
    base_url = f"{CENTRAL_URL}/{version}"
    jar = cache / name
    sha = cache / (name + ".sha256")
    # The checksum is published last: a jar alone is an unfinished download.
    if sha.exists():
        try:
            if not jar.is_file() or not sha.is_file() or digest(jar) != checksum(sha.read_text("ascii")):
                raise ValueError("missing or mismatched cache files")
        except (OSError, ValueError) as error:
            raise ValueError(f"invalid CLI cache; remove {cache} and retry") from error
        return jar

    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="download-", dir=cache) as temporary:
        staging = Path(temporary)
        staged_sha = staging / sha.name
        staged_jar = staging / jar.name
        download(f"{base_url}/{sha.name}", staged_sha, base_url)
        expected = checksum(staged_sha.read_text("ascii"))
        download(f"{base_url}/{jar.name}", staged_jar, base_url)
        if digest(staged_jar) != expected:
            raise ValueError("CLI SHA-256 mismatch; download was not cached or executed")
        os.replace(staged_jar, jar)
        os.replace(staged_sha, sha)
    return jar


def release_version(value):
    if not re.fullmatch(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)", value):
        raise argparse.ArgumentTypeError("--cli-version must be a stable release version in X.Y.Z form")
    return value


def main(args):
    parser = argparse.ArgumentParser(add_help=False, allow_abbrev=False)
    parser.add_argument("--cli-version", required=True, type=release_version)
    try:
        selected, args = parser.parse_known_args(args)
    except SystemExit as error:
        return error.code
    try:
        java = shutil.which("java")
        if java is None:
            raise ValueError("Java 17 or newer must be installed on PATH")
        jar = cli_jar(selected.cli_version)
        with tempfile.TemporaryDirectory(prefix="facepalm-reports-") as output:
            options = [] if any(arg == "--output" or arg.startswith("--output=") for arg in args) else [
                "--output", output]
            return subprocess.run([java, "-jar", str(jar), *options, *args], check=False).returncode
    except (OSError, ValueError) as error:
        print(f"Facepalm: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
