#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Nikolas Charalambidis
"""Exercise the release workflow's actual shell block without network access or credentials."""

import hashlib
import itertools
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[2]
CLI = "facepalm-maven-plugin-1.2.0-cli.jar"
TRIO = (CLI, CLI + ".asc", CLI + ".sha256")
JAR = b"test cli jar\r\n\x00\xff\n"
CHECKSUM = (hashlib.sha256(JAR).hexdigest() + " *" + CLI + "\n").encode()

# Shell functions intercept every external service. Files and hashes use real coreutils.
MOCKS = r'''
git() { printf '%s\n' v1.1.0 v1.2.0; }
java() { echo '    java.runtime.version = 17-test'; }
gpg() {
  echo verify >> calls
  [[ "$FAIL" != signature ]] && [[ "$(cat "$4")" == signature* ]]
}
gh() {
  printf '%s\n' "$*" >> calls
  case "$2" in
    view)
      [[ "$EXISTS" == true ]] || return 1
      if [[ $# -gt 3 ]]; then
        [[ "$FAIL" != list ]] || return 1
        find remote -type f -exec basename {} \;
      fi ;;
    download)
      [[ "$FAIL" != download ]] || return 1
      cp "remote/$5" "$7/$5" ;;
    create|upload)
      [[ "$FAIL" != "$2" ]] || return 1
      for arg in "$@"; do
        if [[ "$arg" == target/* ]]; then
          [[ -f "$arg" ]] || return 1
          [[ ! -f "remote/${arg##*/}" ]] || return 1
          cp "$arg" remote/
        fi
      done ;;
    *) return 1 ;;
  esac
}
'''


def release_script():
    """Extract the literal block of the named step; fail if its structure changes."""
    workflow = (ROOT / ".github/workflows/deploy.yaml").read_text(encoding="utf-8")
    step = workflow.split("        id: github_release\n", 1)[1]
    block = step.split("        run: |\n", 1)[1]
    lines = []
    for line in block.splitlines():
        if line.strip() and not line.startswith("          "):
            break
        lines.append(line)
    return textwrap.dedent("\n".join(lines))


class ReleaseAssetsTest(unittest.TestCase):
    def run_release(self, existing=(), fail="", changed=None, missing=None, highest="v1.2.0", exists=False):
        with tempfile.TemporaryDirectory(prefix="facepalm-release-test-") as directory:
            root = Path(directory)
            (root / "target").mkdir()
            (root / "remote").mkdir()
            content = {CLI: JAR, CLI + ".asc": b"signature rebuilt", CLI + ".sha256": CHECKSUM}
            for name, value in content.items():
                if name != missing:
                    (root / "target" / name).write_bytes(value)
            for suffix in (".jar", ".pom", "-cyclonedx.json", "-cyclonedx.xml", ".pom.asc"):
                (root / "target" / ("facepalm-maven-plugin-1.2.0" + suffix)).write_text("fixture")
            (root / "provenance").write_text("attestation")
            for name in existing:
                value = b"signature original" if name.endswith(".asc") else content[name]
                (root / "remote" / name).write_bytes(value)
            if exists:
                (root / "remote" / "other.jar").write_bytes(b"preserve other artifacts")
            if changed:
                (root / "remote" / changed).write_bytes(b"conflicting content")
            before = {p.name: p.read_bytes() for p in (root / "remote").iterdir()}
            env = dict(os.environ, VERSION="1.2.0", LAST_TAG="v1.1.0", TIMESTAMP="2026-11-29T00:00:00Z",
                       PROVENANCE="provenance", GITHUB_OUTPUT="outputs", GITHUB_REF_NAME="master",
                       GH_TOKEN="", EXISTS="true" if existing or exists else "false", FAIL=fail)
            mocks = MOCKS.replace("v1.1.0 v1.2.0", "v1.1.0 v1.2.0 " + highest)
            result = subprocess.run([BASH, "-e", "-o", "pipefail", "-c", mocks + release_script()],
                                    cwd=root, env=env, capture_output=True, text=True, timeout=30)
            after = {p.name: p.read_bytes() for p in (root / "remote").iterdir()}
            calls = (root / "calls").read_text() if (root / "calls").exists() else ""
            outputs = (root / "outputs").read_text() if (root / "outputs").exists() else ""
            return result, before, after, calls, outputs

    def test_fresh_release(self):
        result, _, assets, calls, outputs = self.run_release()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(set(TRIO).issubset(assets))
        self.assertEqual(assets[CLI + ".sha256"], CHECKSUM)
        for suffix in (".pom", "-cyclonedx.json", "-cyclonedx.xml", ".intoto.jsonl"):
            self.assertIn("facepalm-maven-plugin-1.2.0" + suffix, assets)
        self.assertIn("--verify-tag --target master", calls)
        self.assertIn("--notes-start-tag v1.1.0", calls)
        self.assertIn("latest=true", outputs)

    def test_every_partial_set_and_complete_rerun_preserve_existing_bytes(self):
        for size in range(1, 4):
            for existing in itertools.combinations(TRIO, size):
                with self.subTest(existing=existing):
                    result, before, after, calls, _ = self.run_release(existing)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(set(after), set(TRIO))
                    for name, value in before.items():
                        self.assertEqual(after[name], value)
                    uploads = [line for line in calls.splitlines() if line.startswith("release upload")]
                    self.assertEqual(len(uploads), int(size != 3))
                    if uploads:
                        for name in TRIO:
                            self.assertEqual("target/" + name in uploads[0].split(), name not in existing)

    def test_existing_release_without_cli_assets(self):
        result, before, after, calls, _ = self.run_release(exists=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(set(TRIO).issubset(after))
        self.assertEqual(before["other.jar"], after["other.jar"])
        self.assertNotIn("release create", calls)

    def test_checksum_checks_download_basename_and_rejects_corruption(self):
        with tempfile.TemporaryDirectory(prefix="facepalm-checksum-test-") as directory:
            root = Path(directory)
            (root / CLI).write_bytes(JAR)
            (root / (CLI + ".sha256")).write_bytes(CHECKSUM)
            command = [BASH, "-c", 'sha256sum --check "' + CLI + '.sha256"']
            valid = subprocess.run(command, cwd=root, capture_output=True)
            self.assertEqual(valid.returncode, 0, valid.stderr)
            (root / CLI).write_bytes(b"corrupted")
            invalid = subprocess.run(command, cwd=root, capture_output=True)
            self.assertNotEqual(invalid.returncode, 0)

    def test_conflicts_stop_before_upload(self):
        for name in TRIO:
            with self.subTest(name=name):
                result, before, after, calls, _ = self.run_release((name,), changed=name)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(before, after)
                self.assertNotIn("release upload", calls)

    def test_service_failures_are_not_success(self):
        for fail in ("list", "download", "upload", "signature", "create"):
            with self.subTest(fail=fail):
                existing = () if fail == "create" else (CLI + ".asc",)
                result, before, after, _, _ = self.run_release(existing, fail=fail)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(before, after)

    def test_missing_local_inputs_stop_before_publication(self):
        for name in TRIO[:2]:
            with self.subTest(name=name):
                result, _, assets, calls, _ = self.run_release(missing=name)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(assets)
                self.assertFalse(calls)

    def test_maintenance_release_does_not_become_latest(self):
        result, _, _, calls, outputs = self.run_release(highest="v1.3.0")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("--latest=false", calls)
        self.assertIn("latest=false", outputs)


if __name__ == "__main__":
    BASH = shutil.which("bash")
    if not BASH:
        raise SystemExit("Bash is required for release asset regression tests")
    unittest.main()
