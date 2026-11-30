# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Nikolas Charalambidis
"""Offline wrapper tests; no downloaded code is executed."""

import hashlib
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

VERSION = "1.2.0"
NAME = f"facepalm-maven-plugin-{VERSION}-cli.jar"
BASE_URL = f"https://repo.maven.apache.org/maven2/dev/nichar/facepalm-maven-plugin/{VERSION}"

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("facepalm_hook", ROOT / ".githooks/facepalm.py")
hook = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(hook)


class WrapperTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.env = patch.dict(os.environ, {"PRE_COMMIT_HOME": self.temporary.name})
        self.env.start()
        self.addCleanup(self.env.stop)

    @staticmethod
    def download(url, destination, base_url):
        content = b"test jar bytes"
        destination.write_bytes(hashlib.sha256(content).hexdigest().encode("ascii")
                                if url.endswith(".sha256") else content)

    def acquire(self):
        with patch.object(hook, "download", side_effect=self.download):
            return hook.cli_jar(VERSION)

    def test_verified_download_and_offline_reuse(self):
        jar = self.acquire()
        self.assertEqual(jar.read_bytes(), b"test jar bytes")
        with patch.object(hook, "download", side_effect=AssertionError("network used")):
            self.assertEqual(hook.cli_jar(VERSION), jar)

    def test_corrupt_or_missing_committed_jar_is_never_used(self):
        jar = self.acquire()
        jar.write_bytes(b"corrupted")
        with self.assertRaisesRegex(ValueError, "invalid CLI cache"):
            hook.cli_jar(VERSION)
        jar.unlink()
        with self.assertRaisesRegex(ValueError, "invalid CLI cache"):
            hook.cli_jar(VERSION)

    def test_cache_environment_precedence_and_empty_fallbacks(self):
        home = Path(self.temporary.name) / "home"
        explicit = Path(self.temporary.name) / "explicit"
        xdg = Path(self.temporary.name) / "xdg"
        cases = [
            ({}, home / ".cache" / "pre-commit"),
            ({"XDG_CACHE_HOME": ""}, home / ".cache" / "pre-commit"),
            ({"PRE_COMMIT_HOME": "", "XDG_CACHE_HOME": ""}, home / ".cache" / "pre-commit"),
            ({"PRE_COMMIT_HOME": "", "XDG_CACHE_HOME": str(xdg)}, xdg / "pre-commit"),
            ({"XDG_CACHE_HOME": str(xdg)}, xdg / "pre-commit"),
            ({"PRE_COMMIT_HOME": str(explicit), "XDG_CACHE_HOME": str(xdg)}, explicit),
            ({"PRE_COMMIT_HOME": str(explicit), "XDG_CACHE_HOME": ""}, explicit),
        ]
        for environment, expected in cases:
            with self.subTest(environment=environment), patch.dict(os.environ, environment, clear=True), patch.object(
                    hook.Path, "home", return_value=home):
                result = hook.cache_directory(VERSION)
                self.assertEqual(result, expected / "facepalm" / VERSION)
                self.assertTrue(result.is_absolute())

    def test_jar_without_checksum_is_downloaded_again_and_reused_offline(self):
        cache = hook.cache_directory(VERSION)
        cache.mkdir(parents=True)
        jar = cache / NAME
        jar.write_bytes(b"interrupted download")
        self.assertEqual(self.acquire(), jar)
        self.assertEqual(jar.read_bytes(), b"test jar bytes")
        self.assertEqual(hook.digest(jar), hook.checksum((cache / (NAME + ".sha256")).read_text("ascii")))
        with patch.object(hook, "download", side_effect=AssertionError("network used")):
            self.assertEqual(hook.cli_jar(VERSION), jar)

    def test_two_first_runs_can_interleave_during_cache_publication(self):
        replace = os.replace
        second_results = []
        first_publication = True

        def interleave(source, destination):
            nonlocal first_publication
            replace(source, destination)
            if first_publication:
                first_publication = False
                # Pause the first run just after its first publication and run a second lookup.
                second_results.append(hook.cli_jar(VERSION))

        with patch.object(hook, "download", side_effect=self.download), patch.object(
                hook.os, "replace", side_effect=interleave):
            jar = hook.cli_jar(VERSION)
        self.assertEqual(second_results, [jar])
        self.assertEqual(jar.read_bytes(), b"test jar bytes")
        sha = jar.with_name(jar.name + ".sha256")
        self.assertEqual(hook.digest(jar), hook.checksum(sha.read_text("ascii")))

    def test_invalid_checksum_or_failed_download_does_not_publish_cache(self):
        for failure in (ValueError("bad checksum"), OSError("interrupted")):
            with self.subTest(failure=failure):
                with patch.object(hook, "download", side_effect=failure):
                    with self.assertRaises(type(failure)):
                        hook.cli_jar(VERSION)
                self.assertFalse((hook.cache_directory(VERSION) / NAME).exists())
                self.assertEqual(list(hook.cache_directory(VERSION).iterdir()), [])

    def test_mismatched_download_is_rejected(self):
        def wrong_download(url, destination, base_url):
            self.download(url, destination, base_url)
            if not url.endswith(".sha256"):
                destination.write_bytes(b"wrong bytes")
        with patch.object(hook, "download", side_effect=wrong_download):
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                hook.cli_jar(VERSION)
        self.assertFalse((hook.cache_directory(VERSION) / NAME).exists())

    def test_checksum_format(self):
        for value in ("", "0" * 63, "g" * 64, "0" * 64 + " filename"):
            with self.assertRaises(ValueError):
                hook.checksum(value)
        self.assertEqual(hook.checksum("A" * 64 + "\n"), "a" * 64)

    def test_versions_have_separate_verified_caches_and_download_urls(self):
        with patch.object(hook, "download", side_effect=self.download) as download:
            for version in ("1.2.0", "1.2.1"):
                jar = hook.cli_jar(version)
                self.assertEqual(jar.parent, Path(self.temporary.name) / "facepalm" / version)
                self.assertEqual(jar.name, f"facepalm-maven-plugin-{version}-cli.jar")
                base = f"https://repo.maven.apache.org/maven2/dev/nichar/facepalm-maven-plugin/{version}"
                self.assertEqual([call.args[0] for call in download.call_args_list[-2:]], [
                    f"{base}/facepalm-maven-plugin-{version}-cli.jar.sha256",
                    f"{base}/facepalm-maven-plugin-{version}-cli.jar"])
        with patch.object(hook, "download", side_effect=AssertionError("network used")):
            hook.cli_jar("1.2.0")
            hook.cli_jar("1.2.1")

    def test_version_argument_forms_are_consumed_without_changing_cli_options(self):
        for selection in (["--cli-version=1.2.1"], ["--cli-version", "1.2.1"]):
            with patch.object(hook, "cli_jar", return_value=Path("selected.jar")) as acquire, patch.object(
                    hook.shutil, "which", return_value="java"), patch.object(
                    hook.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run:
                self.assertEqual(hook.main(["--staged", *selection, "--threads", "2", "--help"]), 0)
                acquire.assert_called_once_with("1.2.1")
                self.assertEqual(run.call_args.args[0][5:], ["--staged", "--threads", "2", "--help"])

    def test_missing_invalid_or_abbreviated_version_fails_before_any_side_effect(self):
        invalid = [[], ["--cli-version"], ["--cli-v=1.2.1"]]
        invalid.extend([["--cli-version=" + value] for value in (
            "", "../1.2.1", "/tmp/1.2.1", "v1.2.1", "1.2", "1.2.1-SNAPSHOT", "01.2.1")])
        with patch.object(hook, "cli_jar") as acquire, patch.object(hook.shutil, "which") as java:
            for selection in invalid:
                with self.subTest(selection=selection):
                    self.assertEqual(hook.main(["--staged", *selection]), 2)
            acquire.assert_not_called()
            java.assert_not_called()
        self.assertEqual(list(Path(self.temporary.name).iterdir()), [])

    def test_download_uses_timeout_and_rejects_external_redirects(self):
        destination = Path(self.temporary.name) / "download"
        with patch.object(hook.urllib.request, "build_opener") as build:
            build.return_value.open.return_value = io.BytesIO(b"downloaded bytes")
            hook.download(BASE_URL + "/jar", destination, BASE_URL)
            self.assertEqual(destination.read_bytes(), b"downloaded bytes")
            build.return_value.open.assert_called_once_with(BASE_URL + "/jar", timeout=30)
            handler = build.call_args.args[0]
            for url in ("http://repo.maven.apache.org/jar", "https://example.invalid/jar"):
                with self.assertRaises(ValueError):
                    handler.redirect_request(None, None, 302, "", {}, url)

    def test_launch_arguments_exit_codes_and_report_cleanup(self):
        jar = self.acquire()
        for code in (0, 1, 2):
            with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                    hook.subprocess, "run", return_value=subprocess.CompletedProcess([], code)) as run:
                args = ["--staged", "--skip-dirs", "a directory,b"]
                self.assertEqual(hook.main(["--cli-version=" + VERSION, *args]), code)
                command = run.call_args.args[0]
                self.assertEqual(command[:3], ["java", "-jar", str(jar)])
                self.assertEqual(command[5:], args)
                self.assertFalse(Path(command[4]).exists())

    def test_explicit_output_is_forwarded_without_duplicate(self):
        self.acquire()
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run:
            hook.main(["--cli-version=" + VERSION, "--staged", "--output=chosen directory"])
            self.assertEqual(run.call_args.args[0][3:], ["--staged", "--output=chosen directory"])

    def test_setup_errors_fail_closed(self):
        with patch.object(hook.shutil, "which", return_value=None):
            self.assertEqual(hook.main(["--cli-version=" + VERSION, "--staged"]), 2)
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook, "cli_jar", side_effect=PermissionError("unwritable cache")):
            self.assertEqual(hook.main(["--cli-version=" + VERSION, "--staged"]), 2)
        self.acquire()
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook.subprocess, "run", side_effect=OSError("cannot launch Java")):
            self.assertEqual(hook.main(["--cli-version=" + VERSION, "--staged"]), 2)
