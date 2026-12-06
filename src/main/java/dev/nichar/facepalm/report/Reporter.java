/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.net.PercentEscaper;
import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.engine.FacepalmLog;
import dev.nichar.facepalm.engine.FacepalmRunner;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.engine.InlineSuppressor;
import dev.nichar.facepalm.engine.ScanReport;
import dev.nichar.facepalm.engine.ScanStatistics;
import dev.nichar.facepalm.engine.Severity;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import freemarker.core.HTMLOutputFormat;
import freemarker.template.Configuration;
import freemarker.template.TemplateExceptionHandler;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

/**
 * Handles the generation of security reports and console logging.
 * Supports HTML and SARIF formats for integration with CI/CD and developer workflows.
 */
@Named
@Singleton
public class Reporter {

    /**
     * Console separator line, matching Maven's standard 72-character width.
     */
    private static final String SEPARATOR = "-".repeat(72);

    @Inject
    private FacepalmConfig context;

    private final FacepalmLog log;

    private final Configuration cfg;

    @Inject
    public Reporter(@Nullable final FacepalmLog log) {
        this.log = log != null ? log : FacepalmLog.console(false);
        cfg = new Configuration(Configuration.VERSION_2_3_32);
        cfg.setClassForTemplateLoading(Reporter.class, "/templates");
        cfg.setDefaultEncoding("UTF-8");
        // Escape every interpolation: file paths and snippets come from the scanned repository.
        cfg.setOutputFormat(HTMLOutputFormat.INSTANCE);
        cfg.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
        cfg.setLogTemplateExceptions(false);
        cfg.setWrapUncheckedExceptions(true);
        cfg.setFallbackOnNullLoopVariable(false);
    }

    /**
     * Generates the selected HTML and SARIF report files.
     */
    public void performReporting(@Nonnull final List<Finding> findings,
                                 @Nonnull final ScanStatistics stats,
                                 @Nonnull final String rootPath,
                                 @Nonnull final String version,
                                 @Nonnull final Path outputPathBase) throws Exception {

        performReporting(findings, stats, rootPath, version, outputPathBase, Path.of(rootPath));
    }

    /** Generates reports with SARIF locations relative to the supplied source root. */
    public void performReporting(@Nonnull final List<Finding> findings,
                                 @Nonnull final ScanStatistics stats,
                                 @Nonnull final String rootPath,
                                 @Nonnull final String version,
                                 @Nonnull final Path outputPathBase,
                                 @Nonnull final Path sarifRoot) throws Exception {
        final var report = buildReport(findings, stats, rootPath, version);
        if (context.getFormats().contains("html")) {
            generateHtml(report, outputPathBase.resolve("facepalm-report.html"));
        }
        if (context.getFormats().contains("sarif")) {
            generateSarif(report, outputPathBase.resolve("facepalm-report.sarif").toFile(), sarifRoot);
        }
    }

    /**
     * Generates an HTML report using Freemarker templates.
     */
    @SuppressFBWarnings(value = "TEMPLATE_INJECTION_FREEMARKER", justification = "The template is bundled in the plugin jar; scan values are data, escaped by HTMLOutputFormat.")
    public void generateHtml(@Nonnull final ScanReport report, @Nonnull final Path outputPath) throws Exception {
        final var temp = cfg.getTemplate("report.html.ftl");
        final var outputFile = outputPath.toFile();
        final var parent = outputPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (final var out = new OutputStreamWriter(new FileOutputStream(outputFile), StandardCharsets.UTF_8)) {
            temp.process(report, out);
        }
        if (context.getScoring().isShowDetails()) {
            log.info("HTML Report generated at: " + outputPath.toAbsolutePath());
        }
    }

    /**
     * Generates a SARIF report for integration with standard security analysis tools.
     */
    public void generateSarif(@Nonnull final ScanReport report, @Nonnull final File outputFile) throws Exception {
        generateSarif(report, outputFile, Path.of(report.getMetadata().getRootPath()));
    }

    /** Generates SARIF locations relative to the supplied Maven source root, or scan root for the CLI. */
    public void generateSarif(@Nonnull final ScanReport report,
                              @Nonnull final File outputFile,
                              @Nonnull final Path sarifRoot) throws Exception {
        final var mapper = new ObjectMapper();
        final var sarif = mapper.createObjectNode();
        sarif.put("$schema", "https://schemastore.azurewebsites.net/schemas/json/sarif-2.1.0-rtm.5.json");
        sarif.put("version", "2.1.0");

        final var runs = sarif.putArray("runs");
        final var run = runs.addObject();

        final var tool = run.putObject("tool");
        final var driver = tool.putObject("driver");
        driver.put("name", "Facepalm");
        driver.put("version", report.getMetadata().getScannerVersion());

        final var rules = driver.putArray("rules");
        report.getRuleDictionary().values().stream().sorted(Comparator.comparing(ScanReport.RuleDefinition::getId))
            .forEach(rule -> {
                final var node = rules.addObject();
                node.put("id", rule.getId());
                node.put("name", rule.getName());
                node.putObject("shortDescription").put("text", rule.getDescription());
            });
        final var results = run.putArray("results");
        final var pathEscaper = new PercentEscaper("/-._~", false);
        final var base = sarifRoot.toAbsolutePath().normalize();
        for (final var leak : report.getLeaks()) {
            for (final var occ : leak.getOccurrences()) {
                if (occ.getSeverity() == Severity.SUPPRESSED) {
                    continue;
                }
                final var result = results.addObject();
                result.put("ruleId", occ.getRuleId());
                result.put("level", switch (occ.getSeverity()) {
                    case ERROR -> "error";
                    case WARNING -> "warning";
                    default -> "note";
                });

                final var message = result.putObject("message");
                message.put("text", (InlineSuppressor.UNUSED.equals(occ.getRuleId())
                    ? "Unused suppression: "
                    : "Secret detected: ") + leak.getMaskedSecret());

                final var locations = result.putArray("locations");
                final var loc = locations.addObject();
                final var phys = loc.putObject("physicalLocation");
                final var file = Path.of(occ.getAbsolutePath()).toAbsolutePath().normalize();
                phys.putObject("artifactLocation").put("uri", file.startsWith(base)
                    ? pathEscaper.escape(base.relativize(file).toString().replace("\\", "/"))
                    : file.toUri().toASCIIString());
                phys.putObject("region").put("startLine", occ.getLineNumber());
            }
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(outputFile, sarif);
        if (context.getScoring().isShowDetails()) {
            log.info("Sarif Report generated at: " + outputFile.toPath().toAbsolutePath());
        }
    }

    /**
     * Aggregates raw discovery findings into a structured report model.
     */
    @Nonnull
    public ScanReport buildReport(@Nonnull final List<Finding> findings,
                                  @Nonnull final ScanStatistics stats,
                                  @Nonnull final String rootPath,
                                  @Nonnull final String version) {
        final var scoringConfig = context.getScoring();

        // Group findings by unique secret fingerprints for deduplicated reporting.
        final var grouped = findings.stream()
            .collect(Collectors.groupingBy(Finding::getDeduplicationHash));

        final var ruleDict = new HashMap<String, ScanReport.RuleDefinition>();
        for (final var finding : findings) {
            ruleDict.putIfAbsent(finding.getPatternName(), ScanReport.RuleDefinition.builder()
                .id(finding.getPatternName()).name(finding.getPatternName())
                .description(InlineSuppressor.UNUSED.equals(finding.getPatternName())
                    ? "Unused suppression marker or entry"
                    : "Automated detection for " + finding.getPatternName())
                .remediation("Revoke the secret immediately and update configuration.").build());
        }

        final var leaks = grouped.entrySet().stream().map(entry -> {
            final var deduplicationHash = entry.getKey();
            final var occs = entry.getValue();
            final var primary = occs.get(0);

            final var maxRisk = occs.stream().mapToInt(Finding::getRiskScore).max().orElse(0);
            final var maxConfidence = occs.stream().mapToInt(Finding::getConfidenceScore).max().orElse(0);
            final var maxScore = occs.stream().mapToDouble(f -> f.getNumericScore(scoringConfig)).max().orElse(0.0);
            final var combinedHistory = occs.stream()
                .flatMap(f -> f.getScoreHistory().stream())
                .distinct()
                .collect(Collectors.toList());

            return ScanReport.UniqueLeak.builder()
                .primaryRuleId(primary.getPatternName())
                .totalRisk(maxRisk)
                .totalConfidence(maxConfidence)
                .aggregateScore(maxScore)
                .severity(occs.stream().map(f -> f.getSeverity(scoringConfig))
                    .filter(severity -> severity != Severity.SUPPRESSED)
                    .max(Comparator.naturalOrder()).orElse(Severity.SUPPRESSED))
                .maskedSecret(primary.getMaskedSecret())
                .hash(deduplicationHash)
                .scoreHistory(combinedHistory)
                .occurrences(occs.stream().map(f -> ScanReport.Occurrence.builder()
                    .relativePath(relative(Path.of(rootPath), f.getContext().getPath()))
                    .severity(f.getSeverity(scoringConfig))
                    .ruleId(f.getPatternName())
                    .absolutePath(f.getContext().getPath().toAbsolutePath().toString())
                    .lineNumber(f.getLineNumber())
                    .snippet(f.getMaskedSnippet())
                    .build()).collect(Collectors.toList()))
                .build();
        })
            // Sort discoveries by descending threat score.
            .sorted(Comparator.comparing(ScanReport.UniqueLeak::getAggregateScore).reversed())
            .collect(Collectors.toList());

        return ScanReport.builder()
            .metadata(ScanReport.RunMetadata.builder()
                .scannerVersion(version)
                .timestamp(Instant.now())
                .rootPath(rootPath)
                .build())
            .summary(ScanReport.ScanSummary.builder()
                .totalLeaksFound(leaks.size())
                .totalOccurrences(findings.size())
                .filesScanned((int) stats.getFilesScanned().sum())
                .criticalCount((int) leaks.stream().filter(l -> l.getSeverity() == Severity.ERROR).count())
                .warningCount((int) leaks.stream().filter(l -> l.getSeverity() == Severity.WARNING).count())
                .errorThreshold(scoringConfig.getErrorThreshold())
                .warningThreshold(scoringConfig.getWarningThreshold())
                .build())
            .ruleDictionary(ruleDict)
            .leaks(leaks)
            .build();
    }

    /** Uses relative paths for descendants of the base, and absolute paths for other files. */
    @Nonnull
    static String relative(@Nonnull final Path base, @Nonnull final Path file) {
        final var normalizedBase = base.toAbsolutePath().normalize();
        final var normalizedFile = file.toAbsolutePath().normalize();
        return normalizedFile.startsWith(normalizedBase)
            ? normalizedBase.relativize(normalizedFile).toString()
            : normalizedFile.toString();
    }

    /**
     * Logs discovery findings and scan statistics to the Maven console.
     */
    public void printLogs(@Nonnull final ScanStatistics stats, @Nonnull final List<Finding> findings) {
        printLogs(stats, findings, false);
    }

    /**
     * Logs the scan result, including whether an incomplete scan will fail the build.
     */
    public void printLogs(@Nonnull final ScanStatistics stats,
                          @Nonnull final List<Finding> findings,
                          final boolean failedOnScanError) {
        final var scoringConfig = context.getScoring();

        // Always list ERROR and WARNING findings with their location, so a failed build or a blocked commit shows
        // where the secret is. showScoring only adds the score breakdown.
        final var reported = findings.stream()
            .filter(f -> f.getSeverity(scoringConfig) == Severity.ERROR
                || f.getSeverity(scoringConfig) == Severity.WARNING)
            .sorted(Comparator.comparing((Finding f) -> f.getNumericScore(scoringConfig)).reversed())
            .toList();
        if (!reported.isEmpty()) {
            log.info(SEPARATOR);
        }
        for (final var f : reported) {
            var message = String.format(Locale.ROOT, "[%s] %s:%d (%s)",
                f.getPatternName(), f.getContext().getPath(), f.getLineNumber(), f.getMaskedSecret());
            if (scoringConfig.isShowScoring()) {
                message += String.format(Locale.ROOT, " - Score: %.1f (R:%d/C:%d)",
                    f.getNumericScore(scoringConfig), f.getRiskScore(), f.getConfidenceScore());
            }

            // Emit high-risk findings at the error level for visibility.
            final Consumer<String> sink = f.getSeverity(scoringConfig) == Severity.ERROR ? log::error : log::warn;
            sink.accept(message);
            if (scoringConfig.isShowScoring()) {
                f.getAdjustments().forEach(adjustment -> sink.accept(String.format(Locale.ROOT,
                    "    - %s (R:%+d/C:%+d)", adjustment.name(), adjustment.risk(), adjustment.confidence())));
            }
        }

        final long info = findings.stream().filter(f -> f.getSeverity(scoringConfig) == Severity.INFO).count();
        final long errors = findings.stream().filter(f -> f.getSeverity(scoringConfig) == Severity.ERROR).count();
        final long warnings = findings.stream().filter(f -> f.getSeverity(scoringConfig) == Severity.WARNING).count();
        final long suppressed = findings.stream().filter(f -> f.getSeverity(scoringConfig) == Severity.SUPPRESSED)
            .count();

        // Emit summary statistics if verbose detail is enabled.
        if (scoringConfig.isShowDetails()) {
            log.info(SEPARATOR);

            log.info("Files discovered: " + stats.getFilesDiscovered().sum());
            log.info("Files excluded:   " + stats.getExclusionBreakdown().values().stream().mapToLong(LongAdder::sum)
                .sum());
            if (log.isDebugEnabled()) {
                stats.getExclusionBreakdown().forEach(
                    (key, value) -> log.debug(String.format(Locale.ROOT, "  %s: %d", key.getDescription(), value
                        .sum())));
            }
            log.info("Files scanned:    " + stats.getFilesScanned().sum());

            log.info(SEPARATOR);

            log.info("Total findings:   " + findings.size());
            log.info("Critical:         " + errors);
            log.info("Warnings:         " + warnings);
            log.info("Suppressed:       " + suppressed);
        }

        log.info(SEPARATOR);

        var statusMessage = failedOnScanError ? "No secrets or sensitive patterns detected in scanned files."
            : "No secrets or sensitive patterns detected. Your secrets are safe.";
        if (errors > 0) {
            statusMessage = "High-risk issues detected! Action required.";
        } else if (warnings > 0) {
            statusMessage = "Warnings detected. Review recommended.";
        } else if (info > 0) {
            statusMessage = "Informational findings detected.";
        } else if (suppressed > 0) {
            statusMessage = "Only suppressed findings detected.";
        }

        // The same decision as the build (#289): FAILURE only when the build fails, with the flag that decided it.
        final var failed = FacepalmRunner.failureMessage(scoringConfig, errors, warnings) != null;
        final var counts = " (" + errors + " critical, " + warnings + " warnings).";
        final String scanResult;
        if (failedOnScanError) {
            scanResult = "FAILURE";
            statusMessage += " The build fails: failOnScanError is true and some paths could not be scanned" + counts;
        } else if (failed) {
            scanResult = "FAILURE";
            final var flag = scoringConfig.isFailOnError() && errors > 0 ? "failOnError" : "failOnWarnings";
            statusMessage += " The build fails: " + flag + " is true" + counts;
        } else if (errors + warnings > 0) {
            scanResult = "WARNINGS";
            final var flag = errors > 0 ? "failOnError" : "failOnWarnings";
            statusMessage += " The build passes: " + flag + " is false" + counts;
        } else {
            scanResult = "SUCCESS";
        }

        if (suppressed > 0) {
            // Always visible, so a reviewer sees that markers hide findings (#12); details in facepalm-findings.json.
            log.info(suppressed
                + " findings suppressed by facepalm:ignore markers or .facepalmignore (finalSeverity SUPPRESSED in "
                + "facepalm-findings.json).");
        }
        log.info(ScanStatisticsReport.from(stats).toLogLine());
        log.info("SCAN RESULT : " + scanResult);
        log.info(SEPARATOR);
        log.info(statusMessage);
    }
}
