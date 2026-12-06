/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.config.ScoringConfig;
import dev.nichar.facepalm.engine.FacepalmLog;
import dev.nichar.facepalm.engine.FileContext;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.engine.InlineSuppressor;
import dev.nichar.facepalm.engine.RecordingLog;
import dev.nichar.facepalm.engine.ScanStatistics;
import dev.nichar.facepalm.engine.ScoringStrategy;
import dev.nichar.facepalm.engine.Severity;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The HTML and SARIF reports must never contain the raw secret, and repository content must be escaped. The console
 * always shows where ERROR and WARNING findings are.
 *
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#nfr-03">NFR-03</a>
 */
class ReporterTest {

    private static final String SECRET = "ghp_s3cr3tV4lu3Th4tMustN3v3rL34k0000";

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Windows file names cannot contain < or >")
    void html_report_masks_secret_and_escapes_repository_content(@TempDir final Path tempDir) throws Exception {
        final var reporter = reporter();
        final var report = reporter.buildReport(List.of(finding(tempDir)), new ScanStatistics(), tempDir.toString(),
            "1.0.0");

        final var html = tempDir.resolve("report.html");
        reporter.generateHtml(report, html);
        final var content = Files.readString(html);

        assertFalse(content.contains(SECRET), "raw secret in HTML");
        assertFalse(content.contains("<script>alert(1)</script>"), "unescaped snippet in HTML");
        assertFalse(content.contains("<img src=x"), "unescaped path in HTML");
        assertTrue(content.contains("&lt;script&gt;"), "escaped snippet expected");
    }

    @Test
    void sarif_report_masks_secret(@TempDir final Path tempDir) throws Exception {
        final var reporter = reporter();
        final var report = reporter.buildReport(List.of(finding(tempDir, 90, 90)), new ScanStatistics(),
            tempDir.toString(), "1.0.0");

        final var sarif = tempDir.resolve("report.sarif");
        reporter.generateSarif(report, sarif.toFile());

        assertFalse(Files.readString(sarif).contains(SECRET), "raw secret in SARIF");
        final var json = new ObjectMapper().readTree(sarif.toFile());
        assertThat(json.path("runs").get(0).path("results")).hasSize(1);
        assertThat(json.path("runs").get(0).path("results").get(0).path("locations").get(0)
            .path("physicalLocation").path("artifactLocation").path("uri").asText())
                .isEqualTo("application.properties");
    }

    @ParameterizedTest
    @CsvSource({
        "project/sub/../application.properties, application.properties",
        "project-other/file #100% caf\u00e9.properties, absolute",
        "project/../outside/file #100% caf\u00e9.properties, absolute" })
    void report_paths_handle_files_inside_and_outside_base(final String path,
                                                           final String expected,
                                                           @TempDir final Path root) throws Exception {
        final var file = root.resolve(path);
        assertReportPath(root.resolve("project/."), file, root.resolve("report.sarif"), expected);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void report_paths_handle_different_windows_drives(@TempDir final Path output) throws Exception {
        assertReportPath(Path.of("D:\\project"), Path.of("C:\\outside\\file #100% caf\u00e9.properties"),
            output.resolve("report.sarif"), "absolute");
    }

    private static void assertReportPath(final Path base,
                                         final Path file,
                                         final Path output,
                                         final String expected) throws Exception {
        final var reporter = reporter();
        final var finding = Finding.builder().patternName("GitHub Token").deduplicationHash("outside")
            .secretValue(SECRET).lineNumber(1).riskScore(90).confidenceScore(90)
            .context(new FileContext(file, "", List.of())).build();
        final var report = reporter.buildReport(List.of(finding), new ScanStatistics(), base.toString(), "test");
        final var normalizedFile = file.toAbsolutePath().normalize();
        assertThat(report.getLeaks().get(0).getOccurrences().get(0).getRelativePath())
            .isEqualTo(expected.equals("absolute") ? normalizedFile.toString() : expected);
        reporter.generateSarif(report, output.toFile());
        final var json = new ObjectMapper().readTree(output.toFile());
        assertThat(json.findValuesAsText("uri"))
            .containsExactly(expected.equals("absolute") ? normalizedFile.toUri().toASCIIString() : expected);
        assertThat(Files.readString(output)).doesNotContain(SECRET, "%2520");
    }

    /**
     * Issue #203: without showScoring, a failing scan printed no file or line.
     */
    @Test
    void console_lists_error_and_warning_findings_with_location_by_default(@TempDir final Path tempDir)
            throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = reporter(capturing(lines));
        final var error = finding(tempDir, 90, 90);
        error.log("Test adjustment", 5, -10);
        final var info = finding(tempDir, 10, 10);

        reporter.printLogs(new ScanStatistics(), List.of(error, info));

        final var location = error.getContext().getPath() + ":1";
        assertThat(lines).contains("ERROR [GitHub Token] " + location + " (ghp_...0000)");
        assertThat(lines).noneMatch(line -> line.contains("Score:"));
        assertThat(lines).noneMatch(line -> line.contains("Test adjustment"));
        assertThat(lines).filteredOn(line -> line.contains(location)).hasSize(1);
        assertThat(lines).noneMatch(line -> line.contains(SECRET));
    }

    @Test
    void console_adds_score_breakdown_with_show_scoring(@TempDir final Path tempDir) throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = reporter(capturing(lines));
        final var config = new FacepalmConfig();
        config.getScoring().setShowScoring(true);
        setContext(reporter, config);

        final var finding = finding(tempDir, 90, 90);
        finding.log("First", 5, -10);
        finding.log("Second", -5, 10);
        reporter.printLogs(new ScanStatistics(), List.of(finding));

        assertThat(lines).anyMatch(line -> line.startsWith("ERROR [GitHub Token] ")
            && line.endsWith(" (ghp_...0000) - Score: 82.8 (R:90/C:90)"));
        final var first = lines.indexOf("ERROR     - First (R:+5/C:-10)");
        assertThat(first).isPositive();
        assertThat(lines).contains("ERROR     - Second (R:-5/C:+10)");
        assertThat(lines.indexOf("ERROR     - Second (R:-5/C:+10)")).isEqualTo(first + 1);
    }

    /**
     * Issue #289: the result line and the status message follow the same decision as the build, for every combination
     * of failOnError and failOnWarnings, with critical findings and with warnings only.
     */
    @ParameterizedTest(name = "failOnError={0}, failOnWarnings={1}, critical={2}")
    @CsvSource({
        "true,  false, true,  FAILURE,  'High-risk issues detected! Action required. The build fails: failOnError is true (1 critical, 1 warnings).'",
        "false, false, true,  WARNINGS, 'High-risk issues detected! Action required. The build passes: failOnError is false (1 critical, 1 warnings).'",
        "false, true,  true,  FAILURE,  'High-risk issues detected! Action required. The build fails: failOnWarnings is true (1 critical, 1 warnings).'",
        "true,  true,  true,  FAILURE,  'High-risk issues detected! Action required. The build fails: failOnError is true (1 critical, 1 warnings).'",
        "true,  false, false, WARNINGS, 'Warnings detected. Review recommended. The build passes: failOnWarnings is false (0 critical, 1 warnings).'",
        "false, false, false, WARNINGS, 'Warnings detected. Review recommended. The build passes: failOnWarnings is false (0 critical, 1 warnings).'",
        "false, true,  false, FAILURE,  'Warnings detected. Review recommended. The build fails: failOnWarnings is true (0 critical, 1 warnings).'",
        "true,  true,  false, FAILURE,  'Warnings detected. Review recommended. The build fails: failOnWarnings is true (0 critical, 1 warnings).'"
    })
    void scan_result_matches_the_build_result(final boolean failOnError,
                                              final boolean failOnWarnings,
                                              final boolean critical,
                                              final String result,
                                              final String message,
                                              @TempDir final Path tempDir) throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = reporter(capturing(lines));
        final var config = new FacepalmConfig();
        config.getScoring().setFailOnError(failOnError);
        config.getScoring().setFailOnWarnings(failOnWarnings);
        setContext(reporter, config);
        final var findings = new ArrayList<Finding>();
        findings.add(finding(tempDir, 70, 70));
        if (critical) {
            findings.add(finding(tempDir, 90, 90));
        }

        reporter.printLogs(new ScanStatistics(), findings);

        assertThat(lines).contains("INFO SCAN RESULT : " + result, "INFO " + message);
    }

    @Test
    void scan_result_fails_for_an_incomplete_scan() throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = new Reporter(new RecordingLog(lines));
        setContext(reporter, new FacepalmConfig());

        reporter.printLogs(new ScanStatistics(), List.of(), true);

        assertThat(lines).contains("INFO SCAN RESULT : FAILURE",
            "INFO No secrets or sensitive patterns detected in scanned files. "
                + "The build fails: failOnScanError is true and some paths could not be scanned (0 critical, 0 warnings).");
    }

    @Test
    void incomplete_scan_keeps_the_findings_summary(@TempDir final Path tempDir) throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = reporter(capturing(lines));

        reporter.printLogs(new ScanStatistics(), List.of(finding(tempDir, 90, 90)), true);

        assertThat(lines).contains("INFO SCAN RESULT : FAILURE",
            "INFO High-risk issues detected! Action required. "
                + "The build fails: failOnScanError is true and some paths could not be scanned (1 critical, 0 warnings).");
    }

    @Test
    void scan_result_is_success_without_reported_findings(@TempDir final Path tempDir) throws Exception {
        final var lines = new ArrayList<String>();
        final var reporter = reporter(capturing(lines));

        reporter.printLogs(new ScanStatistics(), List.of(finding(tempDir, 10, 10)));

        assertThat(lines).contains("INFO SCAN RESULT : SUCCESS", "INFO Informational findings detected.");
    }

    @Test
    void configured_severities_paths_and_suppressions_are_preserved(@TempDir final Path root) throws Exception {
        final var reporter = reporter();
        final var config = new FacepalmConfig();
        config.getScoring().setErrorThreshold(60);
        config.getScoring().setWarningThreshold(30);
        setContext(reporter, config);
        final var error = Finding.builder().patternName("GitHub Token").deduplicationHash("hash90")
            .secretValue(SECRET).lineNumber(1).riskScore(90).confidenceScore(90)
            .context(new FileContext(root.resolve("file #100% caf\u00e9.properties"), "", List.of()))
            .contextSnippet("<script>alert(1)</script> " + SECRET).build();
        final var warning = finding(root, 70, 70);
        final var info = finding(root, 10, 10);
        final var suppressed = finding(root, 100, 100);
        suppressed.suppress("facepalm:ignore", "synthetic fixture");
        final var report = reporter.buildReport(List.of(error, warning, info, suppressed),
            new ScanStatistics(), root.toString(), "1.2.3");
        assertThat(report.getSummary().getCriticalCount()).isEqualTo(1);
        assertThat(report.getSummary().getWarningCount()).isEqualTo(1);
        final var html = root.resolve("report.html");
        reporter.generateHtml(report, html);
        assertThat(Files.readString(html)).contains("1.2.3", "60+", "Suppressed findings", "&lt;script&gt;")
            .doesNotContain(SECRET, "<script>alert(1)</script>");
        final var sarif = root.resolve("report.sarif");
        reporter.generateSarif(report, sarif.toFile());
        final var json = new ObjectMapper().readTree(sarif.toFile());
        assertThat(json.path("version").asText()).isEqualTo("2.1.0");
        final var results = json.path("runs").get(0).path("results");
        assertThat(results).hasSize(3);
        assertThat(results.findValuesAsText("level")).containsExactly("error", "warning", "note");
        assertThat(Files.readString(sarif)).contains("file%20%23100%25%20caf%C3%A9.properties").doesNotContain(SECRET);
    }

    @Test
    void exact_thresholds_and_fixed_severities_classify_reports(@TempDir final Path root) throws Exception {
        final var reporter = reporter();
        final var config = new FacepalmConfig();
        config.getScoring().setStrategy(ScoringStrategy.AVERAGE);
        setContext(reporter, config);
        final var error = finding(root, 80, 80);
        final var warning = finding(root, 40, 40);
        final var fixed = Finding.builder().patternName("Unused Suppression").deduplicationHash("fixed")
            .secretValue("marker").lineNumber(1).riskScore(100).confidenceScore(100)
            .context(new FileContext(root.resolve("app.properties"), "", List.of()))
            .fixedSeverity(Severity.WARNING).build();
        final var report = reporter.buildReport(List.of(error, warning, fixed), new ScanStatistics(),
            root.toString(), "test");
        assertThat(report.getSummary().getCriticalCount()).isEqualTo(1);
        assertThat(report.getSummary().getWarningCount()).isEqualTo(2);
    }

    @Test
    void mixed_group_exports_only_active_occurrences(@TempDir final Path root) throws Exception {
        final var reporter = reporter();
        final var active = finding(root, 70, 70);
        final var suppressed = finding(root, 70, 70);
        suppressed.suppress(".facepalmignore:1", "fixture");
        final var report = reporter.buildReport(List.of(active, suppressed), new ScanStatistics(), root.toString(),
            "test");
        assertThat(report.getLeaks()).hasSize(1);
        assertThat(report.getLeaks().get(0).getSeverity()).isEqualTo(Severity.WARNING);
        final var output = root.resolve("mixed.sarif");
        reporter.generateSarif(report, output.toFile());
        final var json = new ObjectMapper().readTree(output.toFile());
        assertThat(json.path("runs").get(0).path("results")).hasSize(1);
    }

    @Test
    void sarif_uses_repository_base_without_changing_html_paths(@TempDir final Path root) throws Exception {
        final var reporter = reporter();
        final var module = root.resolve("first");
        final var report = reporter.buildReport(List.of(finding(module, 90, 90)), new ScanStatistics(),
            module.toString(), "test");
        assertThat(report.getLeaks().get(0).getOccurrences().get(0).getRelativePath())
            .isEqualTo("application.properties");
        final var output = root.resolve("repo.sarif");
        reporter.generateSarif(report, output.toFile(), root);
        final var json = new ObjectMapper().readTree(output.toFile());
        assertThat(json.findValuesAsText("uri")).containsExactly("first/application.properties");
    }

    @Test
    void sarif_describes_unused_suppressions_without_claiming_a_secret(@TempDir final Path root) throws Exception {
        final var reporter = reporter();
        final var unused = Finding.builder().patternName(InlineSuppressor.UNUSED).deduplicationHash("unused")
            .secretValue("facepalm:ignore").lineNumber(1).fixedSeverity(Severity.WARNING)
            .context(new FileContext(root.resolve("app.properties"), "", List.of())).build();
        final var report = reporter.buildReport(List.of(unused, finding(root, 90, 90)), new ScanStatistics(), root
            .toString(), "test");
        final var output = root.resolve("unused.sarif");
        reporter.generateSarif(report, output.toFile());
        final var json = new ObjectMapper().readTree(output.toFile());
        assertThat(json.findValuesAsText("text")).contains("Unused suppression: facepalm:ignore",
            "Unused suppression marker or entry")
            .doesNotContain("Secret detected: facepalm:ignore");
        assertThat(json.findValuesAsText("text")).anyMatch(value -> value.startsWith("Secret detected: ghp_"));
    }

    private static Finding finding(final Path dir, final int risk, final int confidence) {
        final var path = dir.resolve("application.properties");
        final var line = "token=" + SECRET;
        return Finding.builder()
            .patternName("GitHub Token")
            .deduplicationHash("hash" + risk)
            .secretValue(SECRET)
            .lineNumber(1)
            .context(new FileContext(path, line, List.of(line)))
            .contextSnippet(line)
            .riskScore(risk)
            .confidenceScore(confidence)
            .build();
    }

    /**
     * Log that records "LEVEL message" lines.
     */
    private static FacepalmLog capturing(final List<String> lines) {
        return new RecordingLog(lines);
    }

    private static Finding finding(final Path dir) {
        final var path = dir.resolve("<img src=x onerror=alert(1)>.properties");
        final var line = "token=" + SECRET + " <script>alert(1)</script>";
        return Finding.builder()
            .patternName("GitHub Token")
            .deduplicationHash("hash")
            .secretValue(SECRET)
            .lineNumber(1)
            .context(new FileContext(path, line, List.of(line)))
            .contextSnippet(line)
            .riskScore(90)
            .confidenceScore(90)
            .build();
    }

    private static Reporter reporter() throws ReflectiveOperationException {
        return reporter(FacepalmLog.console(false));
    }

    private static Reporter reporter(final FacepalmLog log) throws ReflectiveOperationException {
        final var reporter = new Reporter(log);
        final var config = new FacepalmConfig();
        config.setScoring(new ScoringConfig());
        setContext(reporter, config);
        return reporter;
    }

    private static void setContext(final Reporter reporter, final FacepalmConfig config)
            throws ReflectiveOperationException {
        final Field field = Reporter.class.getDeclaredField("context");
        field.setAccessible(true);
        field.set(reporter, config);
    }
}
