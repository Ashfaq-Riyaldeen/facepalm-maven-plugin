# Git Hooks

For Facepalm to be effective, it should catch secrets before they are
committed.\
Once a secret enters Git history, removing it is difficult and often
incomplete.

------------------------------------------------------------------------

## Pre-commit Hook (recommended)

Runs on every `git commit`. If Facepalm detects a secret, the commit is
blocked.

Create (or edit):

```sh
.git/hooks/pre-commit
```
```sh
#!/bin/sh

mvn -B -ntp facepalm:scan
RESULT=$?

if [ $RESULT -ne 0 ]; then
    echo "Facepalm: potential secret detected. Commit blocked."
    echo "Check the Maven output above for details."
    exit 1
fi

exit 0
```

### Make it executable

```bash
chmod +x .git/hooks/pre-commit
```

------------------------------------------------------------------------

## Pre-push Hook (optional)

Runs on `git push`. Useful as a second line of defense.

Create (or edit):

```sh
.git/hooks/pre-push
```
```sh
#!/bin/sh

mvn -B -ntp facepalm:scan
RESULT=$?

if [ $RESULT -ne 0 ]; then
    echo "Facepalm: push blocked due to potential secrets."
    exit 1
fi

exit 0
```

------------------------------------------------------------------------

## Without Maven

Projects that do not build with Maven, or machines without Maven, can run the self-contained jar instead (see
[Command Line](cli.md)). It needs only a Java 17 runtime and `git`. `--staged` scans only the files staged for the
commit, with their staged content, so the hook is fast and checks exactly what is committed:

```sh
#!/bin/sh

java -jar .git/hooks/facepalm-maven-plugin-cli.jar --staged --output "$(mktemp -d)" .
RESULT=$?

if [ $RESULT -eq 1 ]; then
    echo "Facepalm: potential secret detected. Commit blocked."
    exit 1
elif [ $RESULT -ne 0 ]; then
    echo "Facepalm: the scan could not run (exit code $RESULT). Commit blocked."
    exit 1
fi

exit 0
```

Download the jar once, for example to `.git/hooks/facepalm-maven-plugin-cli.jar`, where it is neither committed nor
scanned. `--output` keeps the reports out of the working tree.

- **What `--staged` scans:** added, modified, copied and renamed files below the scanned directory. A secret that was
  staged and then removed from the working copy still blocks the commit; a secret only in an unstaged change or an
  untracked file does not. Deleted files and submodules are not scanned, and `skipDirs`, the binary filter, the size
  limit and suppressions apply as in a full scan.
- **Exit codes:** `1` means findings fail the scan, or a file could not be scanned (so a hook never passes a commit
  it could not check; `--fail-on-scan-error=false` turns that off), `2` that it could not run, for example outside a
  Git repository (see [Command Line](cli.md#exit-codes)). The CLI takes the goal's parameters as options, such as
  `--fail-on-warnings`.

------------------------------------------------------------------------

## pre-commit framework

The [pre-commit framework](https://pre-commit.com/) can run Facepalm in any Git repository, including projects without
Java source or a Maven build. Install pre-commit 3.2 or newer, Python 3.10 or newer available as `python` on `PATH`,
a Java 17 or newer runtime available as `java`, and Git. A Python virtual environment is one way to provide the
`python` command on all three supported platforms: Windows, Linux and macOS.

Add this to `.pre-commit-config.yaml`:

```yaml
repos:
  - repo: https://github.com/nikolas-charalambidis/facepalm-maven-plugin
    rev: v1.2.0
    hooks:
      - id: facepalm
        args: [--cli-version=1.2.0]
        # Add CLI options to the same list, for example --fail-on-warnings.
```

Then run:

```sh
pre-commit install
pre-commit run facepalm
```

**Release availability:** this integration targets 1.2.0. Until that tag and its `cli` jar are published on Maven
Central, the example cannot be installed and the first download cannot succeed. Earlier releases do not provide
the required CLI. Tests use a locally built CLI until the published artifact is available.

The hook uses `language: script` with a Python standard-library wrapper instead of depending on a Docker image.
pre-commit does not install a Python environment for script hooks. Newer pre-commit versions call this language
`unsupported_script`; `script` is its compatibility alias.

The required `--cli-version` wrapper option selects the scanner release independently of `rev`, which selects
the hook code. Both `--cli-version=1.2.1` and `--cli-version 1.2.1` are accepted. When upgrading to
`rev: v1.2.1`, also update `args: [--cli-version=1.2.1]` to use that CLI release. There is no default or automatic
version selection: missing or invalid versions fail before downloading or launching Java. Versions must be stable
releases in `X.Y.Z` form. The wrapper consumes this option and forwards other options to the CLI.

The wrapper downloads the selected CLI and its SHA-256 checksum over HTTPS from Maven Central and verifies the
jar before caching or running it. Checksums from the same server protect integrity, but are not independent
publisher authentication. See [release verification](../SECURITY.md#verifying-a-release) for signatures and provenance.
No Maven or Docker installation is needed, and scanning sends no source files to a service.

The versioned cache is under `PRE_COMMIT_HOME/facepalm/<cli-version>` when set, otherwise
`$XDG_CACHE_HOME/pre-commit/facepalm/<cli-version>` or `~/.cache/pre-commit/facepalm/<cli-version>`. Every run checks the cached jar's
checksum. After the first download it works offline. An interrupted download that left a jar without its checksum
is downloaded again automatically. A completed cache with a missing jar, invalid checksum or mismatched content
blocks the scan; remove only the version directory printed in the error and retry. A missing release, download failure
or missing Java also blocks the scan. The wrapper returns `2` for setup failures and preserves the CLI's exit codes.

Reports go to a temporary directory removed after the run, unless `args` supplies `--output`. The hook runs once
even with an empty index. It always scans staged content: `--all-files`, `--files`, and pre-commit filename filters
do not select files for the CLI. Use the [CLI options](cli.md#options) for scanner exclusions. To scan the complete
working tree, run the CLI directly without `--staged`.

------------------------------------------------------------------------

## Important notes

-   The hooks use `mvn -B -ntp` (batch mode, no download progress) rather than
    `mvn -q`: quiet mode hides warnings, so with `failOnWarnings=true` a
    blocked commit would show no file or line.

-   The Maven hooks scan the **working tree**, not only the staged changes
    (the CLI's `--staged` scans only those, see above):
    unstaged edits and untracked files are scanned too, and a secret in an
    unrelated file blocks the commit.

-   Git hooks are **not shared by default**. Each developer must install
    them locally.

-   For teams, consider committing hooks via a tool (e.g. custom setup
    script, or frameworks like Husky).

-   Hooks can be bypassed with:

    ```bash
    git commit --no-verify
    ```

------------------------------------------------------------------------

## Why use hooks?

-   **Local and immediate** --- secrets never leave your machine\
-   **Prevents history poisoning** --- cleanup requires rewriting Git
    history\
-   **Acts as a safety net** --- catches mistakes early
