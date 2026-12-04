# FAQ

## Why did my build fail?

The **Facepalm Maven Plugin** found a potential secret (API key, password, token) in your project. By default, it fails the build if any finding reaches the `errorThreshold` (default: 80).

**What to do?**
1. Check the console logs. Facepalm will show the file and line number.
2. If it's a real secret: **Rotate it immediately.** Deleting it from the current commit is NOT enough if it was already pushed.
3. If it's a false positive: See below.

---

## How do I handle false positives?

No scanner is perfect. If Facepalm flags something that isn't a secret:

1. **Use interpolation placeholders**: Instead of a real key or a realistic-looking fake, use a placeholder that Facepalm recognizes as one:
   - **`${API_KEY}` and `{{ api_key }}`:** values that start with them are not reported at all.
   - **`%API_KEY%`, `<your-api-key>` or `[your-api-key]`:** as the whole value, and other values containing `${...}` or `{{...}}`, they lose 50 risk and 100 confidence points, which keeps them below the warning threshold.
   - **Environment variable names:** a value that is only an upper-case variable name with `_`, such as `server-password: CENTRAL_TOKEN_PASSWORD`, gets the same reduction, because it refers to a secret instead of containing one.
   - **Other templating syntaxes:** these get the same reduction as the whole value, whatever `interpolationPatternRegex` says: `$(VAR)` (Kubernetes, Make), `#{...}` (Spring, Ruby), `@{...}` (MSBuild, PowerShell), `%(name)s` (Python), `<%= ... %>` (ERB), and in general an identifier or a dotted path in braces after a sigil, or in parentheses, such as `~{payments.api-secret}~`. In database URIs (`postgres://`, `mysql://`, `mongodb://`), the password part is checked, so `postgres://$(DB_USER):$(DB_PASSWORD)@host` holds no secret.
   - **Predictable values:** a value of one repeated character or a short repeated unit (`AAAAAAAA`, `abcabcabc`), runs of consecutive characters or keyboard neighbors (`0123456789abcdef`, `qwerty`), or letters and digits that each count up or down (`A1b2C3d4`) gets the same reduction, and no high entropy bonus.
   - **Code and format descriptions:** a value with a method call or an index (`responseHeader.split(" ")[1]`), or a token of at least three lower-case words joined by `:` (the `hostname:port:database:username:password` header of a pgpass file), gets the same reduction.

   See `interpolationPatternRegex` in [configuration](configuration.md#heuristics-evaluators).
2. **Move to test paths**: Files in `test/`, `mock/`, or `spec/` get a significant score reduction.
3. **Add to `.gitignore`**: Facepalm reads your `.gitignore` and reduces the risk score for ignored files that Git does not track. A tracked file (force-added, or committed before it was ignored) is public, so it keeps its full risk; remove it from the index with `git rm --cached <file>`.
   - **Inside a repository**, Git decides which files are ignored, with every `.gitignore` rule: negation (`!file`), deeper files overriding shallower ones, `**` and escapes. `.gitignore` files above the scan root count too, such as the repository root's for a module. Only `.gitignore` files count: `.git/info/exclude` and your global `core.excludesFile` do not, so scores are the same on every machine.
   - **Without Git or outside a repository**, Facepalm reads the `.gitignore` files below the scan root itself, as simple globs without negation, and every file they match gets the reduction.
4. **Adjust Thresholds**: If Facepalm is too sensitive, you can increase the `errorThreshold` in your `pom.xml`.
5. **Know what samples get**: a match on a commented-out line (`# Example: postgresql://...` in `.env`, `// password=...` in code, `<!-- -->` in XML), on a YAML or JSON line with an `example`, `examples`, `x-example` or `default` key (OpenAPI examples), or a JWT that has expired or is unsigned (`"alg": "none"`), loses confidence (see [evaluators](patterns.md)). Like the dummy keywords below, these are discounts, not suppressions: a real secret in a comment is still a leak, and in a production file it can still fail the build. Use an inline marker or `.facepalmignore` for a known sample.
6. **Know what dummy keywords do**: A value containing one of the `dummyKeywords` (such as `placeholder`, `changeme`, `dummy`, `fake`, `example` or `sample`) loses 80 confidence points, but its risk stays. They are not ignored.
   - **Where it is enough:** in test paths or documentation files, where the risk is already lower, the discount usually brings a finding below the thresholds.
   - **Where it is not:** in a production file, a match still fails the build. For example, `password=PLACEHOLDER` in `src/main/resources/application.properties` scores 82.0 (risk 100, confidence 10) with the default `WEIGHTED_QUADRATIC` strategy, which is an ERROR.
7. **Suppress one line inline**: put `facepalm:ignore` on the line of the finding, or `facepalm:ignore-next-line` on the line above it (for lines that cannot take a comment, such as YAML block scalars). The marker is found as text, so any comment syntax works: `// facepalm:ignore`, `# facepalm:ignore`, `<!-- facepalm:ignore -->`, `-- facepalm:ignore`. Text after the marker is an optional reason, recorded in the report: `# facepalm:ignore sample key from the vendor docs`.
   - **One marker, one line:** there is no block or file marker, so one comment cannot hide a whole file. A marker suppresses every finding on its target line.
   - **Still visible:** suppressed findings never fail the build, but the log counts them and `facepalm-findings.json` lists them as `SUPPRESSED` (see [reporting](reporting.md#suppressed-findings)).
   - **Stale markers:** a marker whose line has no finding is reported as an `Unused Suppression` warning. Remove it, so it cannot hide a secret added to that line later.
   - **Repeated values:** a secret value is reported once per file, at its first line, so put the marker there.
   - **Audits:** `-Dfacepalm.suppressions=false` ignores every marker and the `.facepalmignore` file, so CI can still see everything.
8. **Suppress in `.facepalmignore`**: for files that cannot take a comment (plain JSON, generated files), or to review all suppressions in one place, list them in a `.facepalmignore` file at the scan root (the project directory, or `root`). One entry per line; text after ` #` is an optional reason, and lines starting with `#` are comments:

   ```
   # path:line - the findings on one line
   src/main/resources/vendor-sample.json:12  # sample key from the vendor docs
   # path or glob - every finding in the matching files
   src/test/resources/fixtures/**  # generated test data
   # value:<token> - this exact value, in any file
   value:pk_test_public_demo_key_0001  # public test key, safe to commit
   ```

   - **Paths** are relative to the scan root, with `/` as the separator. A path without a line, or a glob (`*`, `**`, `?`, `{a,b}`), suppresses every finding in the files it matches, so use it for generated files only.
   - **Values** are compared verbatim with a finding's value. Use them for tokens that are safe in the repository, such as public test keys, wherever they appear. The file itself is not scanned.
   - **Still visible:** suppressed findings are listed as `SUPPRESSED`, as with inline markers.
   - **Stale entries:** an entry that matches no finding in the scan is reported as an `Unused Suppression` warning at its line in `.facepalmignore`, with a value masked. A moved line therefore shows up twice: the old entry as unused, and the secret again.
   - **Multi-module builds:** each scan reads the `.facepalmignore` at its own root. By default, parents also scan child directories. With `skipReactorModules=true`, excluded children are scanned only by their own executions: move suppressions for those paths into the child module's `.facepalmignore`. Parent entries for excluded children become unused-suppression warnings. Skipped or unselected children, and children with a custom `root`, remain scanned by the parent.
   - **What to use instead:** an interpolation placeholder (item 1) in such files.
9. **Maven-encrypted passwords** (`{...}` from `mvn --encrypt-password`, or `{[name=master,...]...}` from Maven 4 `mvnenc`) in `settings.xml` are reported, but never as an ERROR: their score is capped just below `errorThreshold`. Anyone with the master password in `settings-security.xml` can decrypt them, so they stay visible as warnings and fail the build only with `failOnWarnings`. A `${env.VAR}` placeholder is the safer choice for a committed settings file.

---

## Performance

### Is it slow?
Facepalm does more per match than a plain regex scanner: every candidate is scored by six evaluators (entropy, location, file extension, placeholders, surrounding context, public exposure) before it becomes an `ERROR`, a `WARNING` or nothing at all. That is what keeps test fixtures, placeholders and example values from failing your build, and it costs CPU time, not your attention.

The weekly `End-to-End Scan` benchmark runs the CLI with default options on a GitHub-hosted `ubuntu-26.04` runner (4 cores of an AMD EPYC 9V45, 16 GiB RAM) with Java 17. The runner hardware varies between runs, so read the numbers as an order of magnitude. The [benchmark history](https://www.nikolas-charalambidis.com/facepalm-maven-plugin/benchmarks/) charts every weekly result: these scans and the JMH microbenchmarks of the engine.

#### In a pre-commit hook

The everyday case: a mid-size commit of 50 changed Java files (226 kB), staged in a clone of [spring-framework](https://github.com/spring-projects/spring-framework) `v7.0.0` (11,171 files) and scanned with `--staged`.

| Measurement | Result |
|---|---|
| Hook scan, including JVM startup | 0.93 s |
| Scan only | 0.24 s |
| Peak memory (RSS) | 228 MB |

Most of the hook time is JVM startup. The scan itself, including reading the repository's Git state, takes a quarter of a second, because only the staged files are read.

#### Full scan of a large repository

The worst case: everything below the scan root, as the `scan` goal or the CLI without `--staged` reads it. The corpus is spring-framework `v7.0.0` plus generated files (many small files, a few large ones, long lines): 31,179 files, 106 MB.

| Measurement | Result |
|---|---|
| Scanned | 31,131 files, 104.9 MB; 48 files skipped (binary extensions, skipped directories) |
| Threads | 4 (the default `threads`: the number of CPUs) |
| Full scan, including JVM startup | 10.0 s: about 3,100 files/s, 10.5 MB/s |
| Scan only | 9.2 s: about 3,400 files/s, 11.4 MB/s |
| Peak memory (RSS) | 796 MB |

What keeps the scan short:

- **Parallel processing**: Scans files using all available CPU cores (`threads`), so more cores make it faster.
- **Fast filtering**: Quickly skips binary files, large files (>5MB), and excluded directories.
- **Sisu Indexing**: Fast dependency injection and component discovery.

### Memory usage
Facepalm reads files into memory to perform regex matching. To prevent Out-Of-Memory (OOM) errors, it has a default `maxFileSizeBytes` limit (5MB). Large log files or datasets are automatically skipped. The files being scanned share half of the maximum heap: with a small heap or many threads, large files are scanned one after another instead of running out of memory. If a file still cannot be scanned, the build fails (`failOnScanError`, on by default); with `failOnScanError=false` (`--fail-on-scan-error=false`) the scan logs a warning and continues. In the benchmark above the CLI peaked at 228 MB of resident memory in the hook and at 796 MB on the full scan, with the JVM's default heap limit of a quarter of the RAM; part of that is heap the JVM reserves and collects lazily.

---

## Does it scan my Git history?

No. Facepalm currently only scans the **working directory**. It's designed as a pre-commit shield. If you need to scan your entire Git history for past mistakes, we recommend using tools like **trufflehog** or **gitleaks**.

---

## Why use Facepalm over Gitleaks, and when?

[Gitleaks](https://github.com/gitleaks/gitleaks) is a mature, widely used secret scanner. Facepalm does not replace it. The two tools solve overlapping problems from different angles, so pick based on your setup.

### At a glance

| | Facepalm | Gitleaks |
|---|---|---|
| Maven plugin, configured in `pom.xml`, inherited from a parent POM | Yes | No |
| Fails `mvn verify` by severity (`failOnError`, `failOnWarnings`) | Yes | No |
| Each match scored by entropy, location, extension, placeholders, context and exposure | Yes | No: a rule matches or not (some rules add an entropy threshold) |
| Severity levels `ERROR`, `WARNING`, `INFO` with configurable thresholds | Yes | No |
| Gitignored files discounted (they are never pushed) | Yes | No |
| Maven site report next to PMD and JaCoCo | Yes | No |
| Unused suppressions reported | Yes | No |
| Working tree, including untracked files | Yes | Yes (`gitleaks dir`) |
| Staged files only, for a pre-commit hook | Yes (`--staged`) | Yes (`gitleaks git --staged`) |
| pre-commit framework hook | Yes | Yes |
| Rule set | Curated built-in patterns, see [Patterns](patterns.md) | Larger, community-maintained |
| Speed and memory | About a second per commit in a hook, mostly JVM startup; a full scan spends CPU on scoring, see [Is it slow?](#is-it-slow) | Faster, smaller footprint: a single binary that matches without scoring |
| Runs without a JVM | No: Java 17 | Yes: a single Go binary |
| Git history | No, see [Does it scan my Git history?](#does-it-scan-my-git-history) | Yes |
| SARIF output, baselines, GitHub Action | No | Yes |
| Decoding of encoded secrets, scanning inside archives | No | Yes (opt-in) |

### Why teams pick Facepalm

- **Maven-native, nothing extra to install.** Facepalm is resolved from Maven Central like any other plugin. If your team already has a JDK and Maven, there is no separate binary to download, pin, or get approved in a locked-down environment.
- **Configuration lives in `pom.xml`.** The plugin version and its settings are versioned with the project and can be inherited from a parent POM, so every module and developer runs the same rules.
- **Enforced by the build itself.** The `scan` goal binds to the `verify` phase, so a plain `mvn verify` in CI enforces it without an extra pipeline step. `failOnError` and `failOnWarnings` give a severity-based hard stop (see [Configuration](configuration.md)).
- **Scoring instead of match/no-match.** Each regex match is scored by evaluators for entropy, location (e.g. test paths), file extension, placeholders, surrounding context, and public exposure (gitignored files are discounted). The combined score maps to `ERROR`, `WARNING`, or `INFO`. This reduces noise without maintaining long allowlists.
- **Maven site integration.** `facepalm:report` adds the findings to `mvn site`, next to reports such as PMD and JaCoCo (see [Reporting](reporting.md)).
- **Scans the whole working tree.** Untracked and unstaged files are checked too, so a secret is caught before it is even staged.
- **Suppressions that stay clean.** A `facepalm:ignore` marker or `.facepalmignore` entry that no longer matches a finding is reported as `Unused Suppression`, so stale exceptions do not pile up.
- **Also outside Maven.** From 1.2.0, the self-contained [CLI](cli.md) and the [pre-commit framework hook](git-hooks.md#pre-commit-framework) bring the same scoring to Gradle, npm or any other repository, with only a Java 17 runtime.

### Using both

The tools complement each other. A common setup:

1. **Facepalm** in the Maven build and in the pre-commit hook (see [Git Hooks](git-hooks.md)), as the guardrail every developer runs.
2. **Gitleaks** in CI, scanning the Git history for secrets that slipped in before Facepalm was adopted.

---

## Can I use it outside of Maven?

Yes. From 1.2.0, every release publishes a self-contained jar next to the plugin, `facepalm-maven-plugin-<version>-cli.jar`, that runs with only a Java 17 runtime:

```bash
java -jar facepalm-maven-plugin-<version>-cli.jar [--debug] [--output <dir>] [<directory>]
```

Its options are the goal's parameters, such as `--skip-dirs` or `--fail-on-warnings`, with the same defaults. See [Command Line](cli.md) for the download, the options and the exit codes.

---

## Disclaimer

### Is the plugin author responsible for any damage?
No. By using this software, you agree that the author(s) are not responsible for any damage, data loss, or security breaches. This is explicitly stated in the [LICENSE](../LICENSE) and the [README](../README.md). No automated tool is a substitute for proper security practices.
