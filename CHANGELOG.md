# Changelog

All notable changes, newest first. Each section is the release notes of the
[GitHub Release](https://github.com/nikolas-charalambidis/facepalm-maven-plugin/releases), grouped by category, and is
added by the release workflow. Releases up to 1.1.0, and patch releases of an older line published after a newer
version (for example 1.0.6 after 1.1.1), are listed only on GitHub Releases.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project follows
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

<!-- The release workflow inserts each new release below this line. -->

## [1.1.1](https://github.com/nikolas-charalambidis/facepalm-maven-plugin/releases/tag/v1.1.1) - 2026-11-28

<!-- Release notes generated using configuration in .github/release.yml at v1.1.1 -->

### Performance
* ci: run the integration tests concurrently and stop re-running tests in the site by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/417
### Dependencies
* ci: bump crate-ci/typos from 1.52.0 to 1.52.2 in the actions group by @dependabot[bot] in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/407
### CI and build
* ci: check PR titles against Conventional Commits by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/428
### Other changes
* ci: scan the repository with Facepalm itself by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/319
* fix: validate threads and match skipBinaryRegex and dummyKeywords case-insensitively by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/321
* fix: let Git decide which files .gitignore ignores by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/322
* test: add Jazzer fuzz tests and ClusterFuzzLite by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/323
* fix: keep the site report current, readable and free of absolute paths by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/324
* docs: state the maven-site-plugin version the report needs by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/325
* [Forward release/1.1.x] ci: restore the Maven cache and time out the CodeQL job by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/331
* build: fail the build when coverage drops below 80% by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/350
* ci: set a timeout on every workflow job by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/352
* ci: lint workflows with zizmor and actionlint by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/354
* ci: attach a CycloneDX SBOM to each release by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/358
* ci: report changed-line coverage on every PR by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/362
* test: assert the build result instead of the BUILD FAILURE log line by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/366
* ci: test on several JDK, Maven and OS versions by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/364
* build: check REUSE compliance and the licenses of dependencies [no-forward] by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/378
* ci: raise the JaCoCo minimums to just below current coverage [no-forward] by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/394
* ci: point Dependabot actions updates to release/1.1.x [no-forward] by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/392
* ci: add a CODEOWNERS file [no-forward] by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/393
* ci: fail the build when changed-line coverage is below the minimum by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/395
* ci: check documentation links and spelling by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/397
* ci: check SemVer compatibility against the last release by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/399
* ci: sign release tags with the release GPG key by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/420
* ci: cache Maven distributions and retry downloads in the Compat matrix by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/423
* ci: group release notes by label and keep a changelog by @nikolas-charalambidis in https://github.com/nikolas-charalambidis/facepalm-maven-plugin/pull/426


**Full Changelog**: https://github.com/nikolas-charalambidis/facepalm-maven-plugin/compare/v1.1.0...v1.1.1
