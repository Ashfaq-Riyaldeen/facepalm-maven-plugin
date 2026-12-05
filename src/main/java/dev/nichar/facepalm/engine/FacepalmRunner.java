/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.config.ScoringConfig;
import dev.nichar.facepalm.report.FindingReport;
import dev.nichar.facepalm.report.Reporter;
import dev.nichar.facepalm.report.ScanStatisticsReport;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

/**
 * Orchestrates the scanning lifecycle.
 * Manages gitignore discovery, extraction, scoring, and report serialization.
 */
@Named
@Singleton
public class FacepalmRunner {

    @Inject
    private @Nullable FacepalmLog log;

    @Inject
    private FacepalmConfig context;

    @Inject
    private ScannerEngine engine;

    @Inject
    private Reporter reporter;

    private FacepalmLog getLog() {
        return log != null ? log : FacepalmLog.console(false);
    }

    /**
     * Executes the end-to-end scanning workflow.
     * Evaluates build failure conditions based on discovery results.
     *
     * @param root Base directory to scan.
     * @param outputDir Target directory for findings and reports.
     * @param version Scanner version for metadata.
     */
    public void run(@Nonnull final Path root,
                    @Nonnull final Path outputDir,
                    @Nonnull final String version) throws Exception {
        run(root, outputDir, version, null);
    }

    /**
     * Executes the scanning workflow on the working tree, or only on the staged files (#236).
     *
     * @param root Base directory to scan.
     * @param outputDir Target directory for findings and reports.
     * @param staged The files staged below the root, or {@code null} to scan the working tree.
     */
    public void run(@Nonnull final Path root,
                    @Nonnull final Path outputDir,
                    @Nullable final StagedFiles staged) throws Exception {

        run(root, outputDir, "unknown", staged);
    }

    /** Executes a scan with version metadata and optional staged content. */
    public void run(@Nonnull final Path root,
                    @Nonnull final Path outputDir,
                    @Nonnull final String version,
                    @Nullable final StagedFiles staged) throws Exception {
        run(root, outputDir, version, staged, root);
    }

    /** Executes a scan using a separate location base for SARIF, such as the Maven reactor root. */
    public void run(@Nonnull final Path root,
                    @Nonnull final Path outputDir,
                    @Nonnull final String version,
                    @Nullable final StagedFiles staged,
                    @Nonnull final Path sarifRoot) throws Exception {
        final var formats = context.getFormats();
        getLog().info(staged == null ? "Scanning " + root : "Scanning the staged files in " + root);

        final var resultsFile = new File(outputDir.toFile(), "facepalm-findings.json");
        final var statisticsFile = new File(outputDir.toFile(), ScanStatisticsReport.FILE_NAME);
        // Results of an earlier run must not survive a scan that aborts: the report would render them as current
        // (#228).
        Files.deleteIfExists(resultsFile.toPath());
        Files.deleteIfExists(statisticsFile.toPath());
        Files.deleteIfExists(outputDir.resolve("facepalm-report.html"));
        Files.deleteIfExists(outputDir.resolve("facepalm-report.sarif"));

        final var outcome = engine.scanWithFailures(root, staged);
        final var findings = outcome.findings();
        final var stats = engine.getStats();
        final var failedOnScanError = context.getEngine().isFailOnScanError() && !outcome.failedPaths().isEmpty();

        reporter.printLogs(stats, findings, failedOnScanError);

        // Persist findings for downstream report generation.
        Files.createDirectories(outputDir);
        if (formats.contains("json")) {
            saveFindingsToJson(findings, resultsFile);
        }
        if (formats.contains("html") || formats.contains("sarif")) {
            reporter.performReporting(findings, stats, root.toString(), version, outputDir, sarifRoot);
        }
        // A separate file: facepalm-findings.json is a JSON array that consumers read as a list of findings.
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(statisticsFile, ScanStatisticsReport.from(
            stats));

        final var scoring = context.getScoring();
        final long errors = findings.stream().filter(f -> f.getSeverity(scoring) == Severity.ERROR).count();
        final long warnings = findings.stream().filter(f -> f.getSeverity(scoring) == Severity.WARNING).count();
        final var findingFailure = failureMessage(scoring, errors, warnings);
        if (failedOnScanError) {
            final var failedPaths = outcome.failedPaths().stream()
                .map(root::relativize)
                .map(Path::toString)
                .sorted()
                .collect(Collectors.joining(System.lineSeparator()));
            final var scanFailure = "Facepalm scan failed because failOnScanError is true. Could not scan "
                + outcome.failedPaths().size() + " path(s):" + System.lineSeparator() + failedPaths;
            throw new ScanFailedException(findingFailure == null ? scanFailure
                : findingFailure + System.lineSeparator() + scanFailure);
        }

        if (findingFailure != null) {
            throw new ScanFailedException(findingFailure);
        }
    }

    /**
     * Serializes findings to a machine-readable JSON format for the reporting phase.
     */
    private void saveFindingsToJson(@Nonnull final List<Finding> findings, @Nonnull final File outputFile)
            throws Exception {
        final var parent = outputFile.toPath().toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        final var findingsDto = findings.stream()
            .map(finding -> mapToDto(finding, context.getScoring()))
            .toList();

        final var mapper = new ObjectMapper();
        mapper.writerWithDefaultPrettyPrinter().writeValue(outputFile, findingsDto);
    }

    /**
     * Maps a raw scan finding to a serializable DTO.
     */
    @Nonnull
    public FindingReport mapToDto(@Nonnull final Finding finding, @Nonnull final ScoringConfig config) {
        return FindingReport.builder()
            .patternName(finding.getPatternName())
            .fileAbsolutePath(finding.getContext().getPath().toAbsolutePath().toString())
            .lineNumber(finding.getLineNumber())
            .maskedSecret(finding.getMaskedSecret())
            .contextSnippet(finding.getMaskedSnippet())
            .finalScore(finding.getNumericScore(config))
            .finalSeverity(finding.getSeverity(config).name())
            .riskScore(finding.getRiskScore())
            .confidenceScore(finding.getConfidenceScore())
            .adjustments(List.copyOf(finding.getAdjustments()))
            .build();
    }

    /**
     * Decides whether the build fails for the given finding counts.
     * {@code failOnError} fails on findings at the error threshold; {@code failOnWarnings} fails on any finding at the
     * warning threshold or above, so critical findings count too, independent of {@code failOnError}.
     *
     * @param scoring Failure flags.
     * @param errors Number of findings with severity {@link Severity#ERROR}.
     * @param warnings Number of findings with severity {@link Severity#WARNING}.
     * @return The failure message, or {@code null} if the build passes.
     */
    @Nullable
    public static String failureMessage(@Nonnull final ScoringConfig scoring, final long errors, final long warnings) {
        if (scoring.isFailOnError() && errors > 0) {
            return "Facepalm scan failed: " + errors + " critical findings detected.";
        }
        final long atOrAboveWarning = errors + warnings;
        if (scoring.isFailOnWarnings() && atOrAboveWarning > 0) {
            return "Facepalm scan failed: " + atOrAboveWarning + " findings at or above the warning threshold ("
                + errors + " critical, " + warnings + " warnings) and failOnWarnings is true.";
        }
        return null;
    }
}
