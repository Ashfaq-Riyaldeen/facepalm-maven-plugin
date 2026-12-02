# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Nikolas Charalambidis
"""Exercise the real manifest in a non-Java repository using the locally built CLI.

Usage: python src/test/python/pre_commit_acceptance.py target/<name>-cli.jar
Only the test cache is seeded; the production wrapper has no verification bypass.
"""

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

from test_pre_commit import ROOT, hook


def main(jar):
    version = "1.2.1"
    name = f"facepalm-maven-plugin-{version}-cli.jar"
    git = shutil.which("git")
    with tempfile.TemporaryDirectory(prefix="facepalm-acceptance-") as temporary:
        root = Path(temporary)
        env = dict(os.environ, PRE_COMMIT_HOME=str(root / "cache"),
                   GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        cache = root / "cache" / "facepalm" / version
        cache.mkdir(parents=True)
        shutil.copyfile(jar, cache / name)
        (cache / (name + ".sha256")).write_text(hook.digest(jar), encoding="ascii")
        provider = root / "provider"
        consumer = root / "non-java project"

        def run(command, directory, expected=0):
            result = subprocess.run(command, cwd=directory, env=env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
            if result.returncode != expected:
                raise AssertionError(f"{command}: expected {expected}, got {result.returncode}\n{result.stdout}")
            return result.stdout

        def git_run(directory, *args):
            return run([git, "-c", "core.hooksPath=/dev/null", "-c", "commit.gpgsign=false",
                        "-c", "user.name=Test", "-c", "user.email=test@example.invalid", *args], directory)

        for directory in (provider, consumer):
            directory.mkdir()
            git_run(directory, "init", "-q")
        (provider / ".githooks").mkdir()
        shutil.copyfile(ROOT / ".githooks/facepalm.py", provider / ".githooks/facepalm.py")
        (provider / ".githooks/facepalm.py").chmod(0o755)
        shutil.copyfile(ROOT / ".pre-commit-hooks.yaml", provider / ".pre-commit-hooks.yaml")
        git_run(provider, "add", ".")
        git_run(provider, "update-index", "--chmod=+x", ".githooks/facepalm.py")
        git_run(provider, "commit", "-qm", "test provider")
        revision = git_run(provider, "rev-parse", "HEAD").strip()
        config = consumer / ".pre-commit-config.yaml"
        config.write_text(f'repos:\n- repo: "{provider.as_posix()}"\n  rev: {revision}\n'
                          f'  hooks:\n  - id: facepalm\n    args: [--cli-version={version}]\n', encoding="utf-8")
        git_run(consumer, "add", config.name)
        git_run(consumer, "commit", "-qm", "test setup")
        command = [sys.executable, "-m", "pre_commit", "run", "facepalm", "--verbose"]
        run(command, consumer)  # Empty index must run and pass.
        file = consumer / "a file with spaces.key"
        secret = "-----BEGIN " + "PRIVATE KEY-----\n" + "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7\n" + "-----END " + "PRIVATE KEY-----\n"
        file.write_text("ordinary text\n", encoding="utf-8")
        git_run(consumer, "add", file.name)
        run(command, consumer)
        file.write_text(secret, encoding="utf-8")
        run(command, consumer)  # Secret only in the working copy.
        git_run(consumer, "add", file.name)
        run(command, consumer, 1)
        file.write_text("ordinary text\n", encoding="utf-8")
        run(command, consumer, 1)  # Secret remains in the index.
        git_run(consumer, "add", file.name)
        run(command, consumer)
        assert not (consumer / "target").exists(), "reports polluted the working tree"
        print("PASS: empty, clean, unstaged secret, staged secret, staged-content and spaced-path scenarios")


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve())
