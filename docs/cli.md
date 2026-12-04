# Command Line

Facepalm also runs without Maven, as a self-contained jar. It needs only a Java 17 (or newer) runtime, which is handy
for projects built with Gradle or npm, for Git hooks on machines without Maven, and for CI jobs that do not build the
project.

The jar is published with every release from 1.2.0 on, next to the plugin jar, with the classifier `cli`:
`dev.nichar:facepalm-maven-plugin:<version>:jar:cli`.

## Run with JBang

With [JBang](https://www.jbang.dev/documentation/jbang/latest/installation.html) and a Java 17 (or newer) runtime,
run the latest released CLI without manually downloading the jar:

```bash
jbang facepalm@Nikolas-Charalambidis/facepalm-maven-plugin [options] [<directory>]
jbang facepalm@Nikolas-Charalambidis/facepalm-maven-plugin --help
jbang facepalm@Nikolas-Charalambidis/facepalm-maven-plugin --version
jbang facepalm@Nikolas-Charalambidis/facepalm-maven-plugin --fail-on-warnings /path/to/project
```

JBang downloads the CLI from Maven Central and caches it for subsequent runs. Maven is not required. The options,
directory default and exit codes are the same as when running the jar directly. The catalog is updated by each
release's documentation version PR; availability starts when the 1.2.0 CLI is published to Maven Central.

## Download

From Maven Central (replace `<version>` with 1.2.0 or later):

```bash
VERSION=<version>
curl -fLO "https://repo1.maven.org/maven2/dev/nichar/facepalm-maven-plugin/$VERSION/facepalm-maven-plugin-$VERSION-cli.jar"
```

Alternatively, download from a [GitHub Release](https://github.com/nikolas-charalambidis/facepalm-maven-plugin/releases)
without Maven Central (replace `<version>` with 1.2.0 or later):

```bash
VERSION=<version>
CLI="facepalm-maven-plugin-$VERSION-cli.jar"
BASE="https://github.com/nikolas-charalambidis/facepalm-maven-plugin/releases/download/v$VERSION"
curl -fLO "$BASE/$CLI"
curl -fLO "$BASE/$CLI.asc"
curl -fLO "$BASE/$CLI.sha256"
sha256sum --check "$CLI.sha256"
```

Run the checksum check from the directory containing the downloaded files. On macOS, use
`shasum -a 256 --check "$CLI.sha256"`. The checksum detects corruption; verify the detached signature to authenticate
the jar using the release key documented in [Security Policy](../SECURITY.md#verifying-a-release):

```bash
gpg --keyserver keyserver.ubuntu.com --recv-keys 2A6F082AE43FB92C78DF927354B7C6F007C94F62
gpg --verify "$CLI.asc" "$CLI"
```

The release also includes build provenance (`.intoto.jsonl`). Check the provenance with:

```bash
gh attestation verify facepalm-maven-plugin-$VERSION-cli.jar --repo nikolas-charalambidis/facepalm-maven-plugin
```

With Maven at hand, `mvn dependency:copy -Dartifact=dev.nichar:facepalm-maven-plugin:$VERSION:jar:cli -DoutputDirectory=.`
fetches it too.

## Run

```bash
java -jar facepalm-maven-plugin-<version>-cli.jar [options] [<directory>]
```

`<directory>` is the directory to scan (default: the current one). `--help` lists every option with its default,
`--version` prints the version.

## Options

The options are the parameters of the `scan` goal (see [Configuration](configuration.md)) under kebab-case names, with
the same defaults and the same meaning. A configuration gives the same findings and the same pass or fail on the command
line as in Maven.

| Option | Maven parameter | Default |
|---|---|---|
| `--output <dir>` | (`project.build.directory`) | `<directory>/target`: where selected reports and `facepalm-statistics.json` are written |
| `--formats <format,...>` | `formats` | `json`; supported: `json`, `html`, `sarif` |
| `--threads <n>` | `threads` | the number of CPUs |
| `--max-file-size-bytes <bytes>` | `maxFileSizeBytes` | `5242880` |
| `--skip-binary-regex <regex>` | `skipBinaryRegex` | `.*\.(png\|jpg\|jpeg\|gif\|pdf\|zip\|jar\|class\|tar\|gz\|exe\|dll)$` |
| `--skip-dirs <dir,...>` | `skipDirs` | the default skip directories |
| `--use-default-skip-dirs[=<true\|false>]` | `useDefaultSkipDirs` | not set: `--skip-dirs` replaces the defaults, with a deprecation warning |
| `--suppressions[=<true\|false>]` | `facepalm.suppressions` | `true` |
| `--scoring-strategy <strategy>` | `scoring.strategy` | `WEIGHTED_QUADRATIC` |
| `--error-threshold <score>` | `errorThreshold` | `80` |
| `--warning-threshold <score>` | `warningThreshold` | `40` |
| `--fail-on-error[=<true\|false>]` | `failOnError` | `true` |
| `--fail-on-warnings[=<true\|false>]` | `failOnWarnings` | `false` |
| `--fail-on-scan-error[=<true\|false>]` | `failOnScanError` | `true` |
| `--show-scoring[=<true\|false>]` | `showScoring` | `false` |
| `--show-details[=<true\|false>]` | `showDetails` | `false` |
| `--show-processed[=<true\|false>]` | `showProcessed` | `false` |
| `--show-skipped[=<true\|false>]` | `showSkipped` | `false` |
| `--staged` | (CLI only) | off: scan only the files staged for the next commit, with their staged content (see below) |
| `--debug` | (`mvn -X`) | off: log at DEBUG level, list processed and skipped files, and print stack traces |

- **Booleans:** `--fail-on-warnings` alone means `true`; turn an option off with `=false`, such as
  `--fail-on-error=false`.
- **Lists:** `--skip-dirs` is comma-separated like `-DskipDirs=a,b` in Maven: values are stripped, and blank and
  duplicate values are dropped. For example, `--skip-dirs logs,tmp --use-default-skip-dirs` adds two directories to
  the defaults.
- **Not on the command line:** the nested configuration of the goal (`evaluators`, `postProcessing`); the CLI uses its
  defaults.

The log looks like the Maven goal's: every ERROR and WARNING finding with its file, line and masked secret.

## Staged files

`--staged` scans only the files staged for the next commit, for a pre-commit hook (see
[Git Hooks](git-hooks.md#without-maven)). It needs `git` on the `PATH` and a directory inside a Git work tree;
otherwise the CLI exits with `2`.

- **Files:** added, modified, copied and renamed files below `<directory>`, from
  `git diff --cached --diff-filter=ACMR`. Deleted files and submodules are not scanned.
- **Content:** the staged version of the blob, not the working copy. A secret that was staged and then removed from
  the file is still found; one only in an unstaged change is not.
- **Git processes:** a fixed number, whatever the size of the commit: one `git cat-file --batch-check` for the sizes
  and one `git cat-file --batch` process for the contents.
- **Filters:** `--skip-dirs`, the binary filter, the size limit, inline markers and `.facepalmignore` apply as in a
  full scan. Findings are reported at the file's path and the line of the staged content.
- **Nothing staged:** the scan passes with exit code `0`.

## Exit codes

| Code | Meaning |
|---|---|
| `0` | No finding fails the scan. Findings below the thresholds, or not failing under `--fail-on-error` / `--fail-on-warnings`, are logged only. |
| `1` | Findings fail the scan, by the same rules as `failOnError` and `failOnWarnings` in Maven, or a file could not be read or analyzed or a directory could not be visited (unless `--fail-on-scan-error=false`). |
| `2` | Invalid arguments (the usage is printed), or the scan could not run, for example because of an invalid `--skip-binary-regex`, an unwritable output directory, or `--staged` without `git` or outside a Git repository. Only `--debug` prints the stack trace. |

## Running from an IDE

`dev.nichar.facepalm.FacepalmCLI` is a plain main class. Import the project as a Maven project into IntelliJ IDEA,
Eclipse or VS Code (with the Java extension), and run `FacepalmCLI` with program arguments such as
`--output /tmp/facepalm /path/to/project`. The default module classpath is enough; `provided` dependencies are not
needed.

The version comes from `facepalm-version.properties`, which Maven filters when it processes the resources. The IDEs do
this when they build an imported Maven project; if the resources were not processed, the version shows as `unknown`.

In code and tests, call `FacepalmCLI.run(args)`: it returns the exit code without stopping the JVM, unlike `main`.

## See also

- [Git Hooks](git-hooks.md#without-maven) - a pre-commit hook that runs the jar.
- [Configuration](configuration.md) - what each parameter does.

## Select report formats

Use `--formats json,html,sarif` to generate the selected finding reports under `--output`. The default is `json`. Statistics are written independently of this selection.
