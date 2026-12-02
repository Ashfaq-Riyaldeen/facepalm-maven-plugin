# 🤦‍♂️ Facepalm Maven Plugin

[![CI](https://github.com/nikolas-charalambidis/facepalm-maven-plugin/actions/workflows/build.yaml/badge.svg?branch=master)](https://github.com/nikolas-charalambidis/facepalm-maven-plugin/actions/workflows/build.yaml)
[![Coverage](https://www.nikolas-charalambidis.com/facepalm-maven-plugin/badges/jacoco.svg)](https://www.nikolas-charalambidis.com/facepalm-maven-plugin/jacoco/index.html)
[![Maven Central](https://img.shields.io/maven-central/v/dev.nichar/facepalm-maven-plugin)](https://central.sonatype.com/artifact/dev.nichar/facepalm-maven-plugin)
[![Java](https://img.shields.io/badge/Java-17%2B-blue)](https://openjdk.org/projects/jdk/17/)
[![License](https://img.shields.io/github/license/nikolas-charalambidis/facepalm-maven-plugin)](LICENSE)

[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/nikolas-charalambidis/facepalm-maven-plugin/badge)](https://scorecard.dev/viewer/?uri=github.com/nikolas-charalambidis/facepalm-maven-plugin)
[![OpenSSF Best Practices](https://www.bestpractices.dev/projects/16636/badge)](https://www.bestpractices.dev/projects/16636)

One commit.  
One leaked API key.  
One **$55,444.78 bill**.

That’s not hypothetical. It actually happened to a student who accidentally exposed their Google Cloud credentials publicly:

https://www.reddit.com/r/googlecloud/comments/1noctxi/student_hit_with_a_5544478_google_cloud_bill

Once a secret hits Git, it’s not “deleted”.  
It’s **forever**. In history, forks, clones, caches, bots.

---

## What this plugin does

**Facepalm** scans your entire repository and stops you before you:

- Commit API keys
- Leak passwords
- Push tokens
- Accidentally publish secrets that cost real money

The goal is simple: stop the mistake before it leaves your machine.

---

## Why you want this

- Secrets leak silently
- Bots scan GitHub constantly
- Abuse starts within minutes
- Cleanup is painful (and often impossible)

This is a guardrail, not a report.

```mermaid
flowchart LR
    A[Edit code] --> B[git commit]
    B --> C{pre-commit hook<br/>mvn facepalm:scan}
    C -- secret found --> X[🤦 Commit blocked]
    C -- clean --> D[Local history]
    D --> E[git push]
    E --> F[Remote / CI]
    F --> G[Forks, clones, bots]

    style X fill:#d33,color:#fff
    style G fill:#555,color:#fff
```

---

## Recommended setup (important)

Add it to your `pom.xml`:

```xml
<plugin>
    <groupId>dev.nichar</groupId>
    <artifactId>facepalm-maven-plugin</artifactId>
    <version>1.1.1</version>
    <executions>
        <execution>
            <goals>
                <goal>scan</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

To be effective, hook it into a Git pre-commit hook.
Running it only in CI is too late: by then the secret may already be in Git history.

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

Make it executable:

```bash
chmod +x .git/hooks/pre-commit
```

This repository scans itself on every commit and CI build, with this setup and the hooks in [`.githooks`](.githooks).

---

## How it works

```mermaid
flowchart LR
    W[Walk repository] --> F{Filter}
    F -.-> S["Skipped<br/>skipDirs, binary, too large"]
    F --> X["Scan each file in parallel<br/>1. Extract: regex patterns<br/>2. Evaluate: entropy, location, extension,<br/>placeholder, context, exposure<br/>3. Post-process: composite scoring, dedup"]
    X --> SV{Severity}
    SV -- "ERROR: failOnError or failOnWarnings<br/>WARNING: failOnWarnings" --> FAIL[Build fails]
    SV -- otherwise --> OK[Build passes]
```

---

## Philosophy

You don’t need another report.
You need a hard stop before damage happens.
Zero regret.

___

## Compatibility

Requires Java 17+ and Maven 3.6.3+. Every pull request runs the integration tests (`facepalm:scan` and `facepalm:report`) on these combinations:

| OS | JDK (Temurin) | Maven |
|---|---|---|
| Linux | 17, 21, 25 | 3.6.3, 3.9.16, 4.0.0-rc-7 |
| Windows | 17 | 3.9.16 |
| macOS | 17 | 3.9.16 |

On Maven 3.6.3, `facepalm:report` in a site build needs a newer `maven-site-plugin`, see [Reporting](docs/reporting.md).

___

## Documentation

- [Configuration](docs/configuration.md) - Parameters, defaults, and examples.
- [Git Hooks](docs/git-hooks.md) - Pre-commit and pre-push setup.
- [Command Line](docs/cli.md) - Run Facepalm without Maven: `java -jar facepalm-maven-plugin-<version>-cli.jar`.
- [Detection Patterns](docs/patterns.md) - What is detected and how to extend.
- [Reporting](docs/reporting.md) - How to generate reports.
- [FAQ](docs/faq.md) - False positives, performance, and more.
- [Versioning](docs/versioning.md) - The SemVer policy, the public contract, and the release lines.
- [Site](https://www.nikolas-charalambidis.com/facepalm-maven-plugin/) - Site
- [Security](SECURITY.md#verifying-a-release) - Signatures, build provenance, and the CycloneDX SBOM of each release.
- [Changelog](CHANGELOG.md) - Changes in each release, by category.

___

## License

This project is licensed under the Apache License, Version 2.0 - see the [LICENSE](LICENSE) file for details.

___

## Disclaimer

**IMPORTANT: This software is provided "as is", without warranty of any kind.**  
The author(s) are not responsible for any damage, data loss, or security breaches caused by the use (or misuse) of this plugin. While Facepalm is designed to catch secrets, no tool is 100% accurate. You are solely responsible for your own security and credentials.

## Contributor design documentation

- [Architecture](docs/architecture.md): components, data flow and extension points.
- [Architecture decision records](docs/adr/README.md): context, decisions and consequences.
- [Requirements](docs/requirements.md): behavior and bidirectional test references.
- [Roadmap](docs/roadmap.md): milestone themes and planned work.

The contributor pages are also included in the generated Maven site (`mvn site`).
