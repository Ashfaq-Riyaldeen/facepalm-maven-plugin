# Configuration

This document provides a comprehensive list of all configuration parameters available for the **Facepalm Maven Plugin**.

## Core Parameters

These parameters control the basic execution of the scan.

| Parameter | Property | Default | Description |
|-----------|----------|---------|-------------|
| `skip` | `facepalm.skip` | `false` | Skip the scan and the report, for example in one module of a multi-module build (`<skip>true</skip>` in that module, or `-Dfacepalm.skip=true`). The scan goal logs that it was skipped; the report is left out of the site. |
| `skipReactorModules` | `skipReactorModules` | not set | `true`: skip descendant reactor module directories whose `scan` execution is enabled. `false`: retain whole-tree scans without the migration hint. Not set: retain whole-tree scans and log a hint once when enabling the option would exclude a descendant module. Ignored when `root` is explicitly configured. In 2.0.0 this becomes the default. |
| `root` | `root` | `${project.basedir}` | Root directory for scanning. The build fails if it does not exist or is not a readable directory. |
| `formats` | `formats` | `json` | Comma-separated finding reports: `json`, `html`, `sarif` (for example `<formats>json,html,sarif</formats>` or `-Dformats=json,html,sarif`). Names are case-insensitive; whitespace and duplicates are ignored. Empty selection uses `json`; unknown names fail before scanning. A literal POM configuration takes precedence over `-Dformats`, as for other parameters. |
| `threads` | `threads` | Available Processors | Concurrent threads for scanning. Must be at least 1; otherwise the build fails. |
| `maxFileSizeBytes` | `maxFileSizeBytes` | `5242880` (5MB) | Maximum file size in bytes; larger files are ignored. |
| `skipBinaryRegex` | `skipBinaryRegex` | `.*\\.(png\|jpg\|jpeg\|gif\|pdf\|zip\|jar\|class\|tar\|gz\|exe\|dll)$` | Regex to identify binary files to skip by name, matched case-insensitively against the whole file name (`.*\\.Designer\\.cs` also skips `form1.designer.cs`). Other files are skipped as binary only if more than 5 % of their first 8 KB are control bytes; a few NUL bytes or UTF-16 without a byte order mark are still scanned as text. |
| `skipDirs` | `skipDirs` | `.git, .svn, .hg, .idea, .vscode, .mvn, .gradle, target, node_modules, dist, build, out, .next` | Directories to exclude from scanning (comma-separated via CLI). Matched against directory names inside the scanned project only; excluded directories are not entered. Build output names (`target`, `build`, `out`, `dist`) match only directly under a module root: the scanned directory or a directory with `pom.xml`, `build.gradle`, `build.gradle.kts` or `package.json`. Source packages such as `com/acme/build` are therefore scanned. All other names match at any depth. Dotfiles such as `.env` are scanned. Whether a configured value adds to the defaults or replaces them depends on `useDefaultSkipDirs`, see below. |
| `useDefaultSkipDirs` | `useDefaultSkipDirs` | not set | `true`: `skipDirs` adds to the default skip directories. `false`: only `skipDirs` is skipped; with an empty `skipDirs`, nothing is. Not set: a configured `skipDirs` replaces the defaults, as in 1.0.x, and the build logs a deprecation warning. In 2.0.0, `skipDirs` adds to the defaults when this is not set. |

In multi-module builds, opt in with `<skipReactorModules>true</skipReactorModules>` in the inherited plugin configuration or `-DskipReactorModules=true`. Each enabled module then owns its findings and reports; a child with `<skip>true</skip>` remains scanned by its parent. A child with an explicit `root`, including a module property, also stays covered by the parent, so files outside that custom root are still scanned; overlapping files can appear in both reports. Unselected modules (`-N` or `-pl`) remain covered by the parent too. Selection follows Maven's actual reactor: Maven 4 can include descendants of a selected parent. For lifecycle builds, a child whose bound scan phase is not reached also stays covered by the parent: for example, a parent scanning at `validate` still scans a child bound to `verify` when running `mvn validate`. If the invocation metadata or lifecycle phase cannot establish that a child scan will run, the parent retains coverage. Without this option, parents continue scanning child directories as in 1.1.x. Opting in can move the build failure from the parent to the child that owns the finding.

Direct scans also support this option, including `mvn facepalm:scan -DskipReactorModules=true`, fully qualified goal names, and named executions such as `facepalm:scan@custom`. They do not require a lifecycle binding: each selected module runs the requested scan directly. The child's plugin configuration and selected execution (`default-cli`, or the named execution) determine whether it skips its scan; a different lifecycle execution's `skip` setting does not apply. Execution configuration overrides plugin-level configuration, following Maven's normal rules. Skipped children remain covered by the parent.

Effective skip directories (an empty `skipDirs`, such as `-DskipDirs=`, counts as not set):

| `useDefaultSkipDirs` | `skipDirs` | Skipped directories |
|---|---|---|
| not set | not set | the defaults |
| not set | `a,b` | `a`, `b` (replaces the defaults; deprecation warning) |
| `true` | not set | the defaults |
| `true` | `a,b` | the defaults, `a`, `b` |
| `false` | not set | none |
| `false` | `a,b` | `a`, `b` |
| `showProcessed` | `showProcessed` | `false` | Log every processed file at debug level. |
| `showSkipped` | `showSkipped` | `false` | Log every skipped file at debug level. |
| `suppressions` | `facepalm.suppressions` | `true` | Honor suppressions: inline `facepalm:ignore` and `facepalm:ignore-next-line` markers and the `.facepalmignore` file at the scan root (see the [FAQ](faq.md#how-do-i-handle-false-positives)). `false` reports every finding as if neither existed and does not report unused markers or entries, for audits in CI: `-Dfacepalm.suppressions=false`. |

## Scoring & Thresholds

Facepalm uses a scoring engine (0-100) to determine if a finding is critical.

| Parameter | Property | Default | Description |
|-----------|----------|---------|-------------|
| `scoringStrategy` | `scoring.strategy` | `WEIGHTED_QUADRATIC` | Strategy used to combine risk and confidence. Available values: `AVERAGE`, `GEOMETRIC`, `ROOT_MEAN_SQUARE`, `WEIGHTED_QUADRATIC`, `GATEKEEPER`. |
| `errorThreshold` | `errorThreshold` | `80` | Score threshold for high-risk findings (Critical). |
| `warningThreshold` | `warningThreshold` | `40` | Score threshold for moderate-risk findings (Warning). |
| `showScoring` | `showScoring` | `false` | Add the final score and each ordered scoring adjustment (name, risk delta, confidence delta) beneath logged ERROR and WARNING findings. Those findings are always logged with their file, line and masked secret. The JSON output includes adjustments regardless of this setting. |
| `showDetails` | `showDetails` | `false` | Log discovery and exclusion statistics. |
| `failOnError` | `failOnError` | `true` | Fail the build if any finding reaches the error threshold. |
| `failOnWarnings` | `failOnWarnings` | `false` | Fail the build if any finding reaches the warning threshold. Critical findings count too, also with `failOnError=false`. |
| `failOnScanError` | `failOnScanError` | `true` | Fail the build and list the affected paths if a file cannot be read or analyzed (for example for lack of memory), or a directory cannot be visited. Intentional skips such as excluded directories, binary files, and files over the size limit do not count. The CLI option is `--fail-on-scan-error`. |

Turn this policy off with `mvn facepalm:scan -DfailOnScanError=false` to report the affected paths as warnings and continue, for example for a directory the build user cannot read; excluding it with `skipDirs` keeps the policy on. It applies independently of the finding thresholds.

## Advanced Configuration

### Detection patterns (`<patterns>`)

| Sub-parameter | Default | Description |
|---------------|---------|-------------|
| `overrides` | empty | Additional detector definitions (`name`, `regex`, `risk`, `confidence`, `multiLine`), appended to the built-ins. Empty overrides retain the defaults. |
| `disabledPatterns` | empty | Exact detector names to disable, as nested `<name>` elements or comma-separated names. Unknown names and an empty effective registry fail configuration. |

See [Custom Patterns](patterns.md#custom-patterns) for the XML example, validation and matching rules.

### Heuristics (`<evaluators>`)

Refine how Facepalm evaluates risk and legitimacy.

| Sub-parameter | Default                                         | Description |
|---------------|-------------------------------------------------|-------------|
| `interpolationPatternRegex` | `.*(?:\$\{[^}]+}\|\{\{[^}]+}}).*\|%[A-Za-z_][A-Za-z0-9_]*%\|<[A-Za-z_][A-Za-z0-9_ .-]*>\|\[[A-Za-z_][A-Za-z0-9_ .-]*]` | Regex to detect placeholders. `${VAR}` and `{{ var }}` may appear anywhere in the value; `%VAR%`, `<your-key>` and `[your-key]` must be the whole value, so URL-encoded passwords are not suppressed. Other templating syntaxes such as `$(VAR)`, `#{...}` and `~{...}~` are recognized in addition to this regex (see the [FAQ](faq.md#how-do-i-handle-false-positives)). |
| `highRiskExtensions` | `.env, .properties, .yml, .yaml, .conf, .ini`   | Extensions that increase the risk score. A file matches when its name ends with the extension (`app.env`) or, for a dotfile, starts with the extension and a dot (`.env.local`, `.env.production`), unless it also ends with a low-risk extension (`.env.example`). |
| `lowRiskExtensions` | `.md, .txt, .csv, .log, .example, .sample`      | Extensions that decrease the risk score. |
| `dummyKeywords` | `dummy, your_api_key, insert_here, placeholder, place_holder, replace_me, changeme, change_me, fake, example, sample` | Keywords indicating fake data, matched case-insensitively, with `-` and spaces equal to `_`. A value containing one loses 80 confidence points; its risk stays, so it is not ignored (see the [FAQ](faq.md#how-do-i-handle-false-positives)). A configured list replaces the defaults. |
| `prodPathMarkers` | `src/main/, .env, config`                       | Path markers indicating production environments. Matched against the path relative to the scanned project (see below). |
| `testPathMarkers` | `test, mock, spec`                              | Path markers indicating test environments. Matched against the path relative to the scanned project (see below). |
| `prodContextMarkers` | `prod, live`                                    | Surrounding code keywords indicating production use. Matched as whole words in the finding's line and its neighbors, without the secret itself: `live` in `sk_live_...` or `deliver` does not count. |
| `mockContextMarkers` | `example, dummy, fake, mock`                    | Surrounding code keywords indicating mock use. Matched as whole words; a dotted name such as `smtp.example.com` does not count. |

Path markers are matched against the path relative to the scanned project, so directories above it (for example a CI workspace named `test-env`) never affect scoring, and `/` and `\` separators behave the same:

- A marker made of letters and digits only (`test`, `mock`, `spec`, `config`) matches a whole word of a path segment, split at punctuation and camelCase boundaries, optionally plural: `src/test/`, `__tests__`, `FooTest.java` and `app.spec.ts` match, `latest` and `contest` do not.
- Any other marker (`src/main/`, `.env`) matches at the start of a path segment: `.env` matches `.env` and `.env.local`.

### Post-Processing (`<postProcessing>`)

Noise reduction settings.

| Sub-parameter | Default | Description |
|---------------|---------|-------------|
| `highVolumeThreshold` | `15` | Maximum number of reported findings (WARNING or above) in a single file. When a file has more, its findings from generic patterns get a score penalty (risk -25, confidence -30), because such files are usually logs or datasets. Findings from format-specific patterns (base confidence 90 or more, such as AWS access keys, GitHub tokens or private keys) never get the penalty, so more leaked keys cannot make a file pass. Findings are not removed. |

---

## Example `pom.xml`

```xml
<plugin>
    <groupId>dev.nichar</groupId>
    <artifactId>facepalm-maven-plugin</artifactId>
    <version>1.1.1</version>
    <configuration>
        <errorThreshold>85</errorThreshold>
        <failOnWarnings>true</failOnWarnings>
        <!-- Replaces the defaults, so all default directories are repeated before the added bin and logs. -->
        <skipDirs>.git,.svn,.hg,.idea,.vscode,.mvn,.gradle,target,node_modules,dist,build,out,.next,bin,logs</skipDirs>
        <evaluators>
            <!-- Replaces the default keywords, so the defaults are repeated before the added test_key and fake_secret. -->
            <dummyKeywords>
                <keyword>dummy</keyword>
                <keyword>your_api_key</keyword>
                <keyword>insert_here</keyword>
                <keyword>placeholder</keyword>
                <keyword>place_holder</keyword>
                <keyword>replace_me</keyword>
                <keyword>changeme</keyword>
                <keyword>change_me</keyword>
                <keyword>fake</keyword>
                <keyword>example</keyword>
                <keyword>sample</keyword>
                <keyword>test_key</keyword>
                <keyword>fake_secret</keyword>
            </dummyKeywords>
        </evaluators>
    </configuration>
</plugin>
```

## CLI Usage

You can override parameters directly from the command line:

```bash
mvn facepalm:scan -Dscoring.strategy=GATEKEEPER -DfailOnWarnings=true -DshowDetails=true
```
