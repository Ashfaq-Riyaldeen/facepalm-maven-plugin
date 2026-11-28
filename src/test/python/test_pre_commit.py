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
    def download(url, destination):
        content = b"test jar bytes"
        destination.write_bytes(hashlib.sha256(content).hexdigest().encode("ascii")
                                if url.endswith(".sha256") else content)

    def acquire(self):
        with patch.object(hook, "download", side_effect=self.download):
            return hook.cli_jar()

    def test_verified_download_and_offline_reuse(self):
        jar = self.acquire()
        self.assertEqual(jar.read_bytes(), b"test jar bytes")
        with patch.object(hook, "download", side_effect=AssertionError("network used")):
            self.assertEqual(hook.cli_jar(), jar)

    def test_corrupt_or_incomplete_cache_is_never_used(self):
        jar = self.acquire()
        jar.write_bytes(b"corrupted")
        with self.assertRaisesRegex(ValueError, "invalid CLI cache"):
            hook.cli_jar()
        jar.unlink()
        with self.assertRaisesRegex(ValueError, "invalid CLI cache"):
            hook.cli_jar()

    def test_invalid_checksum_or_failed_download_does_not_publish_cache(self):
        for failure in (ValueError("bad checksum"), OSError("interrupted")):
            with self.subTest(failure=failure):
                with patch.object(hook, "download", side_effect=failure):
                    with self.assertRaises(type(failure)):
                        hook.cli_jar()
                self.assertFalse((hook.cache_directory() / hook.NAME).exists())
                self.assertEqual(list(hook.cache_directory().iterdir()), [])

    def test_mismatched_download_is_rejected(self):
        def wrong_download(url, destination):
            self.download(url, destination)
            if not url.endswith(".sha256"):
                destination.write_bytes(b"wrong bytes")
        with patch.object(hook, "download", side_effect=wrong_download):
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                hook.cli_jar()
        self.assertFalse((hook.cache_directory() / hook.NAME).exists())

    def test_checksum_format(self):
        for value in ("", "0" * 63, "g" * 64, "0" * 64 + " filename"):
            with self.assertRaises(ValueError):
                hook.checksum(value)
        self.assertEqual(hook.checksum("A" * 64 + "\n"), "a" * 64)

    def test_download_uses_timeout_and_rejects_external_redirects(self):
        destination = Path(self.temporary.name) / "download"
        with patch.object(hook.urllib.request, "build_opener") as build:
            build.return_value.open.return_value = io.BytesIO(b"downloaded bytes")
            hook.download(hook.BASE_URL + "/jar", destination)
            self.assertEqual(destination.read_bytes(), b"downloaded bytes")
            build.return_value.open.assert_called_once_with(hook.BASE_URL + "/jar", timeout=30)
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
                self.assertEqual(hook.main(args), code)
                command = run.call_args.args[0]
                self.assertEqual(command[:3], ["java", "-jar", str(jar)])
                self.assertEqual(command[5:], args)
                self.assertFalse(Path(command[4]).exists())

    def test_explicit_output_is_forwarded_without_duplicate(self):
        self.acquire()
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run:
            hook.main(["--staged", "--output=chosen directory"])
            self.assertEqual(run.call_args.args[0][3:], ["--staged", "--output=chosen directory"])

    def test_setup_errors_fail_closed(self):
        with patch.object(hook.shutil, "which", return_value=None):
            self.assertEqual(hook.main(["--staged"]), 2)
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook, "cli_jar", side_effect=PermissionError("unwritable cache")):
            self.assertEqual(hook.main(["--staged"]), 2)
        self.acquire()
        with patch.object(hook.shutil, "which", return_value="java"), patch.object(
                hook.subprocess, "run", side_effect=OSError("cannot launch Java")):
            self.assertEqual(hook.main(["--staged"]), 2)
