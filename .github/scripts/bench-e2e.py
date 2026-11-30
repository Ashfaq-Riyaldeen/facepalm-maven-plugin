#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Nikolas Charalambidis
"""End-to-end scan benchmark of the CLI against Gitleaks (#246), run by the Benchmarks workflow.

  bench-e2e.py prepare <corpus>
      Clone the pinned tag of a public repository and add generated files. Deterministic: the same script always
      builds the same corpus, so the workflow caches it under the hash of this file.
  bench-e2e.py run --jar <cli.jar> --gitleaks <binary> --corpus <corpus> --out <dir>
      Measure two scenarios: a pre-commit hook on a mid-size staged commit (CLI --staged, gitleaks git --staged)
      and a full scan of the corpus. Time both scanners with hyperfine, measure peak RSS and the CLI's scan-only
      time, and write results.md, results.json and the hyperfine JSON files to <dir>. results.md is also appended
      to the job summary. benchmark.json holds Facepalm's numbers for the benchmark history (#247).
  bench-e2e.py findings --jar <cli.jar> --corpus <corpus> --out <dir> [--baseline <file>] [--update]
      Scan the corpus once in full and once as the hook scenario, and compare the findings with the committed
      baseline (#440): speed work must not change a single result. Fails with a diff when they differ; --update
      rewrites the baseline instead, for a change that alters results on purpose.

The run command needs git, hyperfine and GNU time (/usr/bin/time); findings needs only git and Java. Uses only the
Python standard library.
"""

import argparse
import difflib
import json
import os
from pathlib import Path
import platform
import random
import shutil
import statistics
import string
import subprocess
import sys
import tempfile

# A large public repository, pinned to the commit of its tag: a moved tag must fail, not change the corpus.
REPOSITORY = "https://github.com/spring-projects/spring-framework.git"
TAG = "v7.0.0"
COMMIT = "fe00848be255db1455f0189d9ff28661f301be36"

# Generated files: many small ones, a few large ones below the CLI's 5 MB default size limit (both scanners then
# read the same bytes), and minified files with long lines.
SEED = 246
SMALL_FILES = 20_000
SMALL_FILES_PER_DIRECTORY = 100
LARGE_FILES = 4
LARGE_FILE_BYTES = 4_000_000
LONG_LINE_FILES = 4
LONG_LINES_PER_FILE = 16
LONG_LINE_BYTES = 65_536
EXTENSIONS = (".java", ".kt", ".yaml", ".properties", ".json", ".xml", ".md", ".txt", ".js", ".py")
WORDS = ("account", "address", "amount", "build", "cache", "client", "config", "context", "customer", "data",
         "default", "entry", "event", "factory", "file", "handler", "index", "item", "key", "list", "manager", "message",
         "name", "order", "path", "payment", "port", "query", "record", "request", "response", "result", "service",
         "session", "source", "state", "status", "stream", "table", "target", "task", "timeout", "type", "user",
         "value", "version")

# Measured runs: hyperfine for wall time, GNU time for peak RSS and the CLI's own scan duration.
WARMUP = 2
RUNS = 10
MEMORY_RUNS = 5

# Pre-commit hook: a mid-size commit of real source files, staged in a repository that holds the whole project.
HOOK_FILES = 50
HOOK_WARMUP = 3
HOOK_RUNS = 20

# Findings of the CLI on the corpus (#440), committed next to this directory.
BASELINE = Path(__file__).resolve().parents[1] / "bench" / "findings-baseline.tsv"
BASELINE_HEADER = """\
# Findings of the CLI on the End-to-End corpus (#440): compared on every run of the "Findings on the Corpus" job of
# bench.yaml, which fails when a single finding differs. When a change alters results on purpose (a new pattern, a
# scoring fix), rewrite this file with `bench-e2e.py findings --update` and explain the diff in the pull request.
# Columns: scenario, path, line, pattern, severity, score, risk, confidence, adjustments (risk/confidence).
"""
# Diff lines shown in the job summary; the log has the whole diff.
SUMMARY_DIFF_LINES = 200


def line(rng, index):
    words = rng.sample(WORDS, 4)
    templates = (
        f"    private String {words[0]}{index} = \"{words[1]} {words[2]} {words[3]}\";",
        f"    // {words[0]} {words[1]} {words[2]} {words[3]}",
        f"    return {words[0]}.{words[1]}({words[2]}, {index});",
        f"{words[0]}.{words[1]}: {words[2]}-{words[3]}",
        f"{{\"{words[0]}\": \"{words[1]}\", \"{words[2]}\": {index}}}",
        f"<{words[0]} {words[1]}=\"{words[2]}\">{words[3]}</{words[0]}>",
    )
    return rng.choice(templates)


def token(rng):
    # A high-entropy value in roughly 1 of 50 small files, so the scanners also score candidates. Not a real
    # secret of any provider, and generated at runtime, so the source contains none (the name is split so that the
    # self-scan of this repository does not report the template).
    name = "to" + "ken"
    return f"    {name} = \"{''.join(rng.choices(string.ascii_letters + string.digits, k=40))}\""


def generate(root):
    rng = random.Random(SEED)
    for number in range(SMALL_FILES):
        directory = root / "small" / f"{number // SMALL_FILES_PER_DIRECTORY:03d}"
        directory.mkdir(parents=True, exist_ok=True)
        lines = [line(rng, index) for index in range(rng.randint(10, 60))]
        if rng.random() < 0.02:
            lines.insert(rng.randrange(len(lines)), token(rng))
        name = f"file{number:05d}{EXTENSIONS[number % len(EXTENSIONS)]}"
        (directory / name).write_text("\n".join(lines) + "\n", encoding="ascii")
    (root / "large").mkdir()
    for number in range(LARGE_FILES):
        lines, size, index = [], 0, 0
        while size < LARGE_FILE_BYTES:
            text = line(rng, index)
            lines.append(text)
            size += len(text) + 1
            index += 1
        (root / "large" / f"large{number}.log").write_text("\n".join(lines) + "\n", encoding="ascii")
    (root / "long-lines").mkdir()
    for number in range(LONG_LINE_FILES):
        lines = []
        for _ in range(LONG_LINES_PER_FILE):
            parts, size = [], 0
            while size < LONG_LINE_BYTES:
                part = f"var {rng.choice(WORDS)}{rng.randrange(1000)}={rng.randrange(100000)};"
                parts.append(part)
                size += len(part)
            lines.append("".join(parts))
        (root / "long-lines" / f"bundle{number}.min.js").write_text("\n".join(lines) + "\n", encoding="ascii")


def prepare(corpus):
    if corpus.exists() and any(corpus.iterdir()):
        sys.exit(f"{corpus} is not empty")
    repository = corpus / "spring-framework"
    subprocess.run(["git", "-c", "advice.detachedHead=false", "clone", "--quiet", "--depth", "1", "--branch", TAG,
                    REPOSITORY, str(repository)], check=True)
    head = subprocess.run(["git", "-C", str(repository), "rev-parse", "HEAD"], check=True, text=True,
                          stdout=subprocess.PIPE).stdout.strip()
    if head != COMMIT:
        sys.exit(f"{TAG} is {head}, expected {COMMIT}")
    # The history is not part of the corpus; a directory scan reads only the working tree.
    shutil.rmtree(repository / ".git")
    generate(corpus / "generated")


def corpus_size(corpus):
    files = size = 0
    for directory, _, names in os.walk(corpus):
        for name in names:
            files += 1
            size += os.path.getsize(os.path.join(directory, name))
    return files, size


def timed(command):
    """Runs the command under GNU time; returns the peak RSS in bytes."""
    with tempfile.NamedTemporaryFile("r", suffix=".time") as report:
        subprocess.run(["/usr/bin/time", "-f", "%M", "-o", report.name, *command], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        return int(report.read().split()[-1]) * 1024  # GNU time reports KiB.


def version(command):
    result = subprocess.run(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True)
    return result.stdout.strip().splitlines()[0]


def environment():
    cpu = platform.processor() or "unknown"
    memory = None
    if Path("/proc/cpuinfo").exists():
        for text in Path("/proc/cpuinfo").read_text().splitlines():
            if text.startswith("model name"):
                cpu = text.split(":", 1)[1].strip()
                break
        for text in Path("/proc/meminfo").read_text().splitlines():
            if text.startswith("MemTotal:"):
                memory = int(text.split()[1]) * 1024
    image = os.environ.get("ImageOS")
    if image and os.environ.get("ImageVersion"):
        image += f" {os.environ['ImageVersion']}"
    return {"runner": image or platform.platform(), "cpu": cpu, "cores": os.cpu_count(), "memory_bytes": memory}


def megabytes(value):
    return value / 1_000_000


def git(directory, *args):
    # No user configuration, signing or hooks of the runner may change the benchmark repository. No automatic gc or
    # maintenance either: committing the whole project would start a detached `git gc --auto`, which keeps writing to
    # .git while the scans run and while the temporary directory is removed.
    return subprocess.run(["git", "-C", str(directory), "-c", "user.name=Benchmark",
                           "-c", "user.email=benchmark@example.invalid", "-c", "commit.gpgsign=false",
                           "-c", "core.hooksPath=/dev/null", "-c", "gc.auto=0", "-c", "maintenance.auto=false",
                           *args], check=True, text=True, stdout=subprocess.PIPE).stdout


def hook_repository(corpus, directory):
    """Commits the cloned project, then stages a mid-size change: HOOK_FILES Java files with a few new lines each,
    every tenth with a high-entropy value, so the hook scenario has findings to compare (#440)."""
    shutil.copytree(corpus / "spring-framework", directory)
    git(directory, "init", "-q")
    git(directory, "add", "-A")
    git(directory, "commit", "-q", "-m", "baseline")
    sources = sorted(directory.rglob("*.java"))
    changed = sources[::len(sources) // HOOK_FILES][:HOOK_FILES]
    rng = random.Random(SEED)
    for number, path in enumerate(changed):
        lines = [line(rng, index) for index in range(10)]
        if number % 10 == 0:
            lines.insert(5, token(rng))
        with path.open("a", encoding="utf-8") as stream:
            stream.write("\n".join(lines) + "\n")
    git(directory, "add", "--", *(str(path.relative_to(directory)) for path in changed))
    return len(changed), sum(path.stat().st_size for path in changed)


def measure(name, facepalm, leaks, reports, warmup, runs, out):
    """Times both commands with hyperfine and measures peak RSS and the CLI's scan duration under GNU time."""
    # --shell=none: no shell startup in the measured time, so the paths must not contain spaces.
    if any(" " in part for part in facepalm + leaks):
        sys.exit("paths must not contain spaces")
    timings = out / f"hyperfine-{name}.json"
    subprocess.run(["hyperfine", "--shell=none", "--warmup", str(warmup), "--runs", str(runs),
                    "--export-json", str(timings), "--command-name", "Facepalm", " ".join(facepalm),
                    "--command-name", "Gitleaks", " ".join(leaks)], check=True)
    wall = {result["command"]: result for result in json.loads(timings.read_text())["results"]}
    facepalm_rss, gitleaks_rss, scans = [], [], []
    for _ in range(MEMORY_RUNS):
        facepalm_rss.append(timed(facepalm))
        scans.append(json.loads((reports / "facepalm-statistics.json").read_text()))
        gitleaks_rss.append(timed(leaks))
    return {
        "runs": {"warmup": warmup, "measured": runs, "memory": MEMORY_RUNS},
        "facepalm": {"mean_seconds": wall["Facepalm"]["mean"], "stddev_seconds": wall["Facepalm"]["stddev"],
                     "peak_rss_bytes": statistics.median(facepalm_rss),
                     "scan_seconds": statistics.median(scan["durationMillis"] for scan in scans) / 1000,
                     "files_scanned": scans[-1]["filesScanned"], "bytes_scanned": scans[-1]["bytesScanned"]},
        "gitleaks": {"mean_seconds": wall["Gitleaks"]["mean"], "stddev_seconds": wall["Gitleaks"]["stddev"],
                     "peak_rss_bytes": statistics.median(gitleaks_rss)},
    }


def findings(report, root, scenario):
    """One sorted line per finding of a facepalm-findings.json: everything the public contract fixes (pattern name,
    score, severity, adjustments), without the masked secret and the snippet, which would copy parts of the corpus's
    fake keys into this repository."""
    lines = []
    for finding in json.loads(report.read_text(encoding="utf-8")):
        path = Path(finding["fileAbsolutePath"]).resolve().relative_to(root.resolve()).as_posix()
        adjustments = "; ".join(f"{adjustment['name']} {adjustment['risk']:+}/{adjustment['confidence']:+}"
                                for adjustment in finding["adjustments"])
        lines.append("\t".join((scenario, path, str(finding["lineNumber"]), finding["patternName"],
                                finding["finalSeverity"], repr(finding["finalScore"]), str(finding["riskScore"]),
                                str(finding["confidenceScore"]), adjustments)))
    return sorted(lines)


def check_findings(jar, corpus, out, baseline, update):
    out.mkdir(parents=True, exist_ok=True)
    cli = ["java", "-jar", str(jar), "--fail-on-error=false"]
    # The log lists every finding; the comparison below shows what matters.
    subprocess.run([*cli, "--output", str(out / "full-output"), str(corpus)], check=True, stdout=subprocess.DEVNULL)
    lines = findings(out / "full-output" / "facepalm-findings.json", corpus, "full")
    with tempfile.TemporaryDirectory(prefix="facepalm-hook-") as temporary:
        repository = Path(temporary) / "repository"
        hook_repository(corpus, repository)
        subprocess.run([*cli, "--staged", "--output", str(out / "hook-output"), str(repository)], check=True,
                       stdout=subprocess.DEVNULL)
        lines += findings(out / "hook-output" / "facepalm-findings.json", repository, "hook")
    # The same content as the baseline, so the uploaded file of a failed run can replace it as it is.
    content = BASELINE_HEADER + "\n".join(lines) + "\n"
    (out / "findings.tsv").write_text(content, encoding="utf-8")
    counts = f"{sum(line.startswith('full') for line in lines)} in the full scan, " \
             f"{sum(line.startswith('hook') for line in lines)} in the hook scenario"
    if update:
        baseline.write_text(content, encoding="utf-8")
        print(f"Wrote {baseline}: {counts}.")
        return
    expected = [text for text in baseline.read_text(encoding="utf-8").splitlines()
                if text and not text.startswith("#")]
    if lines == expected:
        report = f"## Findings on the corpus\n\nIdentical to the baseline: {counts}.\n"
        status = 0
    else:
        diff = list(difflib.unified_diff(expected, lines, "baseline", "this run", lineterm="", n=0))
        print("\n".join(diff))
        shown = "\n".join(diff[:SUMMARY_DIFF_LINES])
        more = f"\n\n{len(diff) - SUMMARY_DIFF_LINES} more lines in the log." if len(diff) > SUMMARY_DIFF_LINES else ""
        report = (f"## Findings on the corpus\n\nThe findings differ from `.github/bench/findings-baseline.tsv` "
                  f"({counts}). If the change is intended, rewrite the baseline with `bench-e2e.py findings "
                  f"--update` and explain the diff in the pull request.\n\n```diff\n{shown}\n```{more}\n")
        status = 1
    print(report)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as stream:
            stream.write(report)
    if status:
        sys.exit(status)


def run(jar, gitleaks, corpus, out):
    out.mkdir(parents=True, exist_ok=True)
    files, size = corpus_size(corpus)
    # Both scanners exit 0 on findings: the input is fixed, and hyperfine stops at a failing command.
    cli = ["java", "-jar", str(jar), "--fail-on-error=false"]
    quiet = ["--no-banner", "--log-level", "error", "--exit-code", "0"]
    with tempfile.TemporaryDirectory(prefix="facepalm-hook-") as temporary:
        repository = Path(temporary) / "repository"
        hook_files, hook_bytes = hook_repository(corpus, repository)
        hook = measure("hook", [*cli, "--staged", "--output", str(out / "hook-output"), str(repository)],
                       [str(gitleaks), "git", str(repository), "--pre-commit", "--staged", *quiet],
                       out / "hook-output", HOOK_WARMUP, HOOK_RUNS, out)
    full = measure("full", [*cli, "--output", str(out / "full-output"), str(corpus)],
                   [str(gitleaks), "dir", str(corpus), *quiet], out / "full-output", WARMUP, RUNS, out)
    results = {
        "corpus": {"repository": REPOSITORY, "tag": TAG, "commit": COMMIT, "files": files, "bytes": size},
        "environment": environment(),
        "versions": {"java": version(["java", "-version"]), "gitleaks": version([str(gitleaks), "version"]),
                     "hyperfine": version(["hyperfine", "--version"])},
        "hook": {"files": hook_files, "bytes": hook_bytes, **hook},
        "full": full,
    }
    (out / "results.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    (out / "benchmark.json").write_text(json.dumps(history(results), indent=2) + "\n", encoding="utf-8")
    markdown = table(results)
    (out / "results.md").write_text(markdown, encoding="utf-8")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as stream:
            stream.write(markdown)
    print(markdown)


def history(results):
    """Facepalm's numbers in the customSmallerIsBetter format of github-action-benchmark (#247). Gitleaks is not
    recorded: its timings are a reference, not this project's code, and must not raise regression alerts."""
    entries = []
    for scenario, label in (("hook", f"Hook, {HOOK_FILES} staged files"), ("full", "Full scan")):
        facepalm = results[scenario]["facepalm"]
        entries += [
            {"name": f"{label}: wall time", "unit": "s", "value": round(facepalm["mean_seconds"], 3),
             "range": f"± {facepalm['stddev_seconds']:.3f}"},
            {"name": f"{label}: scan only", "unit": "s", "value": round(facepalm["scan_seconds"], 3)},
            {"name": f"{label}: peak RSS", "unit": "MB", "value": round(megabytes(facepalm["peak_rss_bytes"]), 1)},
        ]
    return entries


def rss(value):
    return f"{megabytes(value):,.0f} MB" if value is not None else "-"


def table(results):
    corpus, env, versions = results["corpus"], results["environment"], results["versions"]
    files, size = corpus["files"], corpus["bytes"]
    hook, full = results["hook"], results["full"]
    hfp, hgl, ffp, fgl = hook["facepalm"], hook["gitleaks"], full["facepalm"], full["gitleaks"]

    def spread(result):
        return f"{result['mean_seconds']:.2f} s ± {result['stddev_seconds']:.2f}"

    def rate(count, length, seconds):
        return f"{count / seconds:,.0f} | {megabytes(length) / seconds:,.1f}"

    memory = f", {env['memory_bytes'] / 2**30:.0f} GiB RAM" if env["memory_bytes"] else ""
    project = (f"[spring-framework]({corpus['repository'].removesuffix('.git')}) `{corpus['tag']}` "
               f"(`{corpus['commit'][:10]}`)")
    return (
        "## Pre-commit hook: a mid-size commit\n\n"
        f"{project} committed to a Git repository, then {hook['files']} changed Java files staged "
        f"({hook['bytes'] / 1000:,.0f} kB).\n\n"
        "| Scan | Wall time | Peak RSS |\n"
        "|---|---|---|\n"
        f"| Facepalm CLI `--staged`, with JVM startup | {spread(hfp)} | {rss(hfp['peak_rss_bytes'])} |\n"
        f"| Facepalm CLI `--staged`, scan only | {hfp['scan_seconds']:.2f} s | - |\n"
        f"| Gitleaks `git --pre-commit --staged` | {spread(hgl)} | {rss(hgl['peak_rss_bytes'])} |\n\n"
        f"- Facepalm scanned {hfp['files_scanned']:,} files ({hfp['bytes_scanned'] / 1000:,.0f} kB): the whole "
        "staged files. Gitleaks scans the lines the staged diff adds.\n"
        f"- {hook['runs']['measured']} hyperfine runs after {hook['runs']['warmup']} warmup runs.\n\n"
        "## Full scan of a large repository\n\n"
        f"{project} without `.git`, plus generated files: {files:,} files, {megabytes(size):,.1f} MB.\n\n"
        "| Scan | Wall time | Files/s | MB/s | Peak RSS |\n"
        "|---|---|---|---|---|\n"
        f"| Facepalm CLI, with JVM startup | {spread(ffp)} | "
        f"{rate(ffp['files_scanned'], ffp['bytes_scanned'], ffp['mean_seconds'])} | {rss(ffp['peak_rss_bytes'])} |\n"
        f"| Facepalm CLI, scan only | {ffp['scan_seconds']:.2f} s | "
        f"{rate(ffp['files_scanned'], ffp['bytes_scanned'], ffp['scan_seconds'])} | - |\n"
        f"| Gitleaks `dir` | {spread(fgl)} | {rate(files, size, fgl['mean_seconds'])} | "
        f"{rss(fgl['peak_rss_bytes'])} |\n\n"
        f"- Facepalm scanned {ffp['files_scanned']:,} files ({megabytes(ffp['bytes_scanned']):,.1f} MB) and skipped "
        f"{files - ffp['files_scanned']:,} (binary extensions, skipped directories); its files/s and MB/s count the "
        "scanned files. Gitleaks' count the whole corpus.\n"
        f"- {full['runs']['measured']} hyperfine runs after {full['runs']['warmup']} warmup runs.\n\n"
        "## Method\n\n"
        "- Wall time: mean ± standard deviation of the hyperfine runs, default options of both scanners.\n"
        f"- Scan only: the median `durationMillis` of `facepalm-statistics.json` over {MEMORY_RUNS} runs (the "
        "`Scanned ... files` log line), without JVM startup.\n"
        f"- Peak RSS: the median maximum resident set size of {MEMORY_RUNS} runs (GNU time).\n"
        f"- Threads: the CLI's default `--threads`, the number of CPUs: {env['cores']}.\n"
        f"- Runner: {env['runner']}, {env['cpu']}, {env['cores']} cores{memory}.\n"
        f"- Versions: {versions['java']}; Gitleaks {versions['gitleaks']}; {versions['hyperfine']}.\n"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("prepare").add_argument("corpus", type=Path)
    measure = commands.add_parser("run")
    measure.add_argument("--jar", type=Path, required=True)
    measure.add_argument("--gitleaks", type=Path, required=True)
    measure.add_argument("--corpus", type=Path, required=True)
    measure.add_argument("--out", type=Path, required=True)
    compare = commands.add_parser("findings")
    compare.add_argument("--jar", type=Path, required=True)
    compare.add_argument("--corpus", type=Path, required=True)
    compare.add_argument("--out", type=Path, required=True)
    compare.add_argument("--baseline", type=Path, default=BASELINE)
    compare.add_argument("--update", action="store_true", help="rewrite the baseline instead of comparing")
    args = parser.parse_args()
    if args.command == "prepare":
        prepare(args.corpus.resolve())
    elif args.command == "findings":
        check_findings(args.jar.resolve(), args.corpus.resolve(), args.out.resolve(), args.baseline.resolve(),
                       args.update)
    else:
        run(args.jar.resolve(), args.gitleaks.resolve(), args.corpus.resolve(), args.out.resolve())


if __name__ == "__main__":
    main()
