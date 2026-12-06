/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import static com.soebes.itf.extension.assertj.MavenITAssertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soebes.itf.jupiter.extension.BeforeEachMaven;
import com.soebes.itf.jupiter.extension.MavenGoal;
import com.soebes.itf.jupiter.extension.MavenJupiterExtension;
import com.soebes.itf.jupiter.extension.MavenOption;
import com.soebes.itf.jupiter.extension.MavenProjectSources;
import com.soebes.itf.jupiter.extension.MavenTest;
import com.soebes.itf.jupiter.extension.MavenVerbose;
import com.soebes.itf.jupiter.extension.SystemProperty;
import com.soebes.itf.jupiter.maven.MavenExecutionResult;
import com.soebes.itf.jupiter.maven.MavenProjectResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.StreamSupport;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Integration tests for the Facepalm Maven Plugin.
 * Manages isolated Maven builds to verify scanner behavior across various project scenarios.
 * <p>
 * Check the build result with {@code isSuccessful()} / {@code isFailure()}, not with the "BUILD FAILURE" log line.
 * Maven 4 logs that line at ERROR level instead of INFO (#365).
 * <p>
 * The tests run concurrently (#416). Each one builds its own copy of the fixture project with its own local
 * repository under {@code target/maven-it}, because the class has no {@code @MavenRepository}; keep it that way, as
 * Maven 3.6.3 does not lock a shared repository ({@link FacepalmMojoITIsolationTest} enforces it).
 * {@code -Dits.parallel=false} runs them one after another.
 *
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#nfr-01">NFR-01</a>
 *
 * @author Nikolas Charalambidis
 */
@MavenJupiterExtension
@Execution(ExecutionMode.CONCURRENT)
class FacepalmMojoIT {

    @BeforeEachMaven
    void prepare_sarif_repository(final MavenProjectResult project, final TestInfo test) throws IOException {
        final var name = test.getTestMethod().orElseThrow().getName();
        final var root = project.getTargetProjectDirectory();
        if (name.equals("sarif_paths_for_nested_maven_project")) {
            Files.createDirectories(root.getParent().resolve(".git"));
        } else if (name.equals("sarif_paths_from_child_worktree")) {
            Files.writeString(root.resolve(".git"), "gitdir: missing-test-metadata");
        } else if (name.equals("sarif_paths_for_partial_reactor")
            || name.equals("reactor_modules_generate_selected_reports")) {
            Files.createDirectories(root.resolve(".git"));
        }
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @MavenOption(value = "-pl", parameter = "first,second")
    @SystemProperty(value = "skipReactorModules", content = "true")
    @SystemProperty(value = "formats", content = "sarif")
    void sarif_paths_for_partial_reactor(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        assertSarifPath(root.resolve("first"), "first/credentials.properties");
        assertSarifPath(root.resolve("second"), "second/credentials.properties");
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @MavenOption(value = "-f", parameter = "first/pom.xml")
    @SystemProperty(value = "skipReactorModules", content = "true")
    @SystemProperty(value = "formats", content = "sarif")
    void sarif_paths_from_child_worktree(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        assertSarifPath(root.resolve("first"), "first/credentials.properties");
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @SystemProperty(value = "skipReactorModules", content = "true")
    @SystemProperty(value = "formats", content = "sarif")
    void sarif_paths_for_nested_maven_project(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        assertSarifPath(root.resolve("first"), root.getFileName() + "/first/credentials.properties");
        assertSarifPath(root.resolve("second"), root.getFileName() + "/second/credentials.properties");
    }

    private static void assertSarifPath(final Path module, final String expected) throws IOException {
        final var sarif = new ObjectMapper().readTree(module.resolve("target/facepalm-report.sarif").toFile());
        Assertions.assertThat(sarif.findValuesAsText("uri")).containsExactly(expected);
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/report_formats_project")
    @MavenGoal("verify")
    @SystemProperty(value = "formats", content = "sarif")
    void pom_configured_report_formats(final MavenExecutionResult result) {
        assertThat(result).isSuccessful();
        final var output = result.getMavenProjectResult().getTargetProjectDirectory().resolve("target");
        Assertions.assertThat(output.resolve("facepalm-findings.json")).exists();
        Assertions.assertThat(output.resolve("facepalm-report.html")).exists();
        Assertions.assertThat(output.resolve("facepalm-report.sarif")).exists();
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/clean_project")
    @MavenGoal("verify")
    @SystemProperty(value = "formats", content = "html,sarif")
    void selected_report_formats(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var output = result.getMavenProjectResult().getTargetProjectDirectory().resolve("target");
        Assertions.assertThat(output.resolve("facepalm-report.html")).exists();
        Assertions.assertThat(output.resolve("facepalm-report.sarif")).exists();
        Assertions.assertThat(output.resolve("facepalm-findings.json")).doesNotExist();
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @SystemProperty(value = "skipReactorModules", content = "true")
    @SystemProperty(value = "formats", content = "json,html,sarif")
    void reactor_modules_generate_selected_reports(final MavenExecutionResult result) throws IOException {
        assertReactorFindings(result);
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        for (final var module : List.of(".", "first", "second")) {
            final var output = root.resolve(module).resolve("target");
            Assertions.assertThat(output.resolve("facepalm-report.html")).exists();
            Assertions.assertThat(output.resolve("facepalm-report.sarif")).exists();
            final var sarif = new ObjectMapper().readTree(output.resolve("facepalm-report.sarif").toFile());
            final var expectedPath = module.equals(".") ? "skipped/credentials.properties"
                : module + "/credentials.properties";
            Assertions.assertThat(sarif.path("runs").get(0).path("results").get(0).path("locations").get(0)
                .path("physicalLocation").path("artifactLocation").path("uri").asText()).isEqualTo(expectedPath);
        }
        Assertions.assertThat(root.resolve("skipped/target/facepalm-report.html")).doesNotExist();
        Assertions.assertThat(root.resolve("skipped/target/facepalm-report.sarif")).doesNotExist();
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_lifecycle_project")
    @MavenGoal("validate")
    @SystemProperty(value = "skipReactorModules", content = "true")
    void reactor_child_with_unreached_scan_phase_stays_covered(final MavenExecutionResult result)
            throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        final var findings = new ObjectMapper().readTree(root.resolve("target/facepalm-findings.json").toFile());
        Assertions.assertThat(findings.size()).isEqualTo(1);
        Assertions.assertThat(findings.get(0).get("fileAbsolutePath").asText().replace('\\', '/'))
            .endsWith("child/credentials.properties");
        Assertions.assertThat(root.resolve("child/target/facepalm-findings.json")).doesNotExist();
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @SystemProperty(value = "skipReactorModules", content = "true")
    void reactor_modules_are_scanned_once(final MavenExecutionResult result)
            throws IOException {
        assertReactorFindings(result);
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_direct_project")
    @MavenGoal("facepalm:scan")
    @SystemProperty(value = "skipReactorModules", content = "true")
    void reactor_direct_goal_uses_default_cli_configuration(final MavenExecutionResult result) throws IOException {
        assertDirectConfigurationFindings(result);
    }

    private static void assertReactorFindings(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        for (final var module : List.of("first", "second", ".")) {
            assertSingleFinding(result, module, module.equals(".") ? "skipped" : module);
        }
        Assertions.assertThat(root.resolve("skipped/target/facepalm-findings.json")).doesNotExist();
    }

    private static void assertDirectConfigurationFindings(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        assertSingleFinding(result, ".", "skipped");
        assertSingleFinding(result, "first", "first");
        assertSingleFinding(result, "unbound", "unbound");
        Assertions.assertThat(result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve("skipped/target/facepalm-findings.json")).doesNotExist();
    }

    private static void assertSingleFinding(final MavenExecutionResult result,
                                            final String module,
                                            final String owner) throws IOException {
        final var findings = new ObjectMapper().readTree(result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve(module).resolve("target/facepalm-findings.json").toFile());
        Assertions.assertThat(findings.size()).isEqualTo(1);
        Assertions.assertThat(findings.get(0).get("fileAbsolutePath").asText().replace('\\', '/'))
            .endsWith(owner + "/credentials.properties");
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    void reactor_legacy_default_keeps_parent_findings(final MavenExecutionResult result)
            throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        Assertions.assertThat(new ObjectMapper().readTree(root.resolve("target/facepalm-findings.json").toFile())
            .size())
            .isEqualTo(3);
        assertThat(result).out().warn().filteredOn(line -> line.startsWith("Child modules are scanned again"))
            .hasSize(1);
    }

    @MavenTest
    @MavenProjectSources(sources = "dev/nichar/facepalm/FacepalmMojoIT/reactor_project")
    @MavenGoal("verify")
    @MavenOption("-N")
    @SystemProperty(value = "skipReactorModules", content = "true")
    void reactor_non_recursive(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        final var root = result.getMavenProjectResult().getTargetProjectDirectory();
        Assertions.assertThat(new ObjectMapper().readTree(root.resolve("target/facepalm-findings.json").toFile())
            .size())
            .isEqualTo(3);
        Assertions.assertThat(root.resolve("first/target/facepalm-findings.json")).doesNotExist();
    }

    @MavenTest
    @MavenGoal("facepalm:scan")
    void custom_patterns_project(final MavenExecutionResult result) throws IOException {
        assertThat(result).isFailure();
        final var json = Files.readString(result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve("target/facepalm-findings.json"));
        final var findings = new ObjectMapper().readTree(json);
        Assertions.assertThat(StreamSupport.stream(findings.spliterator(), false)
            .map(node -> node.get("patternName").asText()).toList())
            .contains("Organization", "Organization Block", "AWS Access Key");
        assertThat(json).doesNotContain("Xk9mQ2vLp7zR4wqN8tY6cB3s", "AKIA" + "Q7RT2WXZ8VLM3NPK");
        assertThat(result).out().plain().noneMatch(line -> line.contains("Xk9mQ2vLp7zR4wqN8tY6cB3s")
            || line.contains("AKIA" + "Q7RT2WXZ8VLM3NPK"));
    }

    @MavenTest
    @MavenGoal("facepalm:scan")
    void disabled_patterns_project(final MavenExecutionResult result) {
        assertThat(result).isSuccessful();
    }

    @MavenTest
    @MavenGoal("facepalm:scan")
    void empty_patterns_project(final MavenExecutionResult result) {
        assertThat(result).isFailure();
        assertThat(result).out().error().anyMatch(line -> line.startsWith("[AWS Access Key]"));
    }

    @MavenTest
    @MavenGoal("facepalm:scan")
    void invalid_patterns_project(final MavenExecutionResult result) {
        assertThat(result).isFailure();
        assertThat(result).out().plain().anyMatch(line -> line.contains("Broken") && line.contains("invalid regex"));
        assertThat(result).out().info().noneMatch(line -> line.startsWith("Starting scan"));
    }

    /**
     * Issue #386: placeholders in templating syntaxes and predictable dummy values are reported as INFO only, so the
     * build passes even with {@code failOnWarnings}.
     */
    @MavenTest
    @MavenGoal("verify")
    void non_secret_values_project(final MavenExecutionResult result) {
        assertThat(result).isSuccessful();

        assertThat(result).out().warn().noneMatch(line -> line.startsWith("["));
        assertThat(result).out().info()
            .contains("Starting scan of 4 files...")
            .contains("SCAN RESULT : SUCCESS");
    }

    /**
     * Verifies scanner success on a clean project baseline.
     */
    @MavenTest
    @MavenGoal("verify")
    // Use "facepalm:report" specifically instead of "site" or "report" because:
    // 1. "site" is a full lifecycle that is too slow for integration tests.
    // 2. "report" is the goal name defined in FacepalmReportMojo.
    // 3. Prefixing with "facepalm:" ensures we target our plugin's goal directly.
    @MavenGoal("facepalm:report")
    @MavenVerbose
    void clean_project(final MavenExecutionResult result) {
        // Verifies the build finished without errors and the scanner log matches expected success.
        assertThat(result).isSuccessful();

        assertThat(result).out().info()
            .contains("Discovered 2 files...")
            .contains("Starting scan of 2 files...")
            .contains("SCAN RESULT : SUCCESS")
            .contains("No secrets or sensitive patterns detected. Your secrets are safe.")
            .contains("BUILD SUCCESS");
    }

    /**
     * Verifies discoveries are logged without breaking the build by default.
     */
    @MavenTest
    @MavenGoal("verify")
    // Use "facepalm:report" specifically instead of "site" or "report" because:
    // 1. "site" is a full lifecycle that is too slow for integration tests.
    // 2. "report" is the goal name defined in FacepalmReportMojo.
    // 3. Prefixing with "facepalm:" ensures we target our plugin's goal directly.
    @MavenGoal("facepalm:report")
    @MavenVerbose
    void dirty_project(final MavenExecutionResult result) throws IOException {
        // Verifies the build finished without errors and the scanner log matches expected success.
        assertThat(result).isSuccessful();

        assertThat(result).out().warn()
            .anyMatch(line -> line.startsWith("[Generic Password Assignment] ") && line.endsWith(
                " - Score: 69.8 (R:85/C:60)"));
        assertThat(result).out().warn()
            .contains("    - Base Pattern Match (R:+50/C:+40)",
                "    - High Risk Configuration File (R:+15/C:+20)");
        assertThat(result).out().warn()
            .anyMatch(line -> fixturePath(line).contains(
                "/FacepalmMojoIT/dirty_project/project/src/main/resources/application.properties:2"));

        assertThat(result).out().info()
            .contains("Discovered 2 files...")
            .contains("Starting scan of 2 files...")
            .contains("SCAN RESULT : WARNINGS")
            .contains("Warnings detected. Review recommended. The build passes: failOnWarnings is false "
                + "(0 critical, 1 warnings).")
            .contains("BUILD SUCCESS");

        final var results = result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve("target/facepalm-findings.json");
        final var findings = new ObjectMapper().readTree(results.toFile());
        final var finding = StreamSupport.stream(findings.spliterator(), false)
            .filter(node -> "Generic Password Assignment".equals(node.get("patternName").asText()))
            .findFirst().orElseThrow();
        final var adjustments = finding.get("adjustments");
        Assertions.assertThat(adjustments.isArray()).isTrue();
        Assertions.assertThat(adjustments.get(0).get("name").asText()).isEqualTo("Base Pattern Match");
        Assertions.assertThat(adjustments.get(0).get("risk").asInt()).isEqualTo(50);
        Assertions.assertThat(adjustments.get(0).get("confidence").asInt()).isEqualTo(40);
        final var extension = StreamSupport.stream(adjustments.spliterator(), false)
            .filter(adjustment -> "High Risk Configuration File".equals(adjustment.get("name").asText()))
            .findFirst().orElseThrow();
        Assertions.assertThat(extension.get("risk").asInt()).isEqualTo(15);
        Assertions.assertThat(extension.get("confidence").asInt()).isEqualTo(20);
        Assertions.assertThat(StreamSupport.stream(adjustments.spliterator(), false)
            .mapToInt(adjustment -> adjustment.get("risk").asInt()).sum()).isEqualTo(finding.get("riskScore").asInt());
        Assertions.assertThat(StreamSupport.stream(adjustments.spliterator(), false)
            .mapToInt(adjustment -> adjustment.get("confidence").asInt()).sum())
            .isEqualTo(finding.get("confidenceScore").asInt());
    }

    /**
     * Verifies that the plugin correctly terminates the build when thresholds are met.
     */
    @MavenTest
    @MavenGoal("verify")
    // Use "facepalm:report" specifically instead of "site" or "report" because:
    // 1. "site" is a full lifecycle that is too slow for integration tests.
    // 2. "report" is the goal name defined in FacepalmReportMojo.
    // 3. Prefixing with "facepalm:" ensures we target our plugin's goal directly.
    @MavenGoal("facepalm:report")
    @MavenVerbose
    void dirty_project_fail_on_warnings(final MavenExecutionResult result) {
        // Verifies the build finished with errors and the scanner log matches expected success.
        assertThat(result).isFailure();

        assertThat(result).out().warn()
            .anyMatch(line -> line.startsWith("[Generic Password Assignment] ") && line.endsWith(
                " - Score: 69.8 (R:85/C:60)"));
        assertThat(result).out().warn()
            .anyMatch(line -> fixturePath(line).contains(
                "/FacepalmMojoIT/dirty_project_fail_on_warnings/project/src/main/resources/application.properties:2"));

        assertThat(result).out().info()
            .contains("Discovered 2 files...")
            .contains("Starting scan of 2 files...")
            // The result line follows the build result, not only the finding counts (#289).
            .contains("SCAN RESULT : FAILURE")
            .contains("Warnings detected. Review recommended. The build fails: failOnWarnings is true "
                + "(0 critical, 1 warnings).");
    }

    /**
     * Verifies that the report goal finds the scan results with a non-default build directory and reporting output
     * directory (issue #71).
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenGoal("facepalm:report")
    @MavenVerbose
    void custom_directories_project(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();
        assertThat(result).out().warn()
            .noneMatch(line -> line.contains("Facepalm results not found"))
            // skipDirs without useDefaultSkipDirs replaces the defaults, as in 1.0.x, with a warning (#258).
            .anyMatch(line -> line.contains("skipDirs replaces the default skip directories. Set useDefaultSkipDirs "
                + "explicitly"));

        final var projectDirectory = result.getMavenProjectResult().getTargetProjectDirectory();
        assertThat(projectDirectory.resolve("build-output/facepalm-findings.json")).exists();
        // A standalone report goal writes to ${project.build.directory}/reports (maven-reporting-impl 4).
        final var report = projectDirectory.resolve("build-output/reports/facepalm-report.html");
        assertThat(report).exists();
        assertThat(Files.readString(report))
            .contains("Generic Password Assignment")
            .doesNotContain("No scan data available");
    }

    /**
     * Verifies that {@code useDefaultSkipDirs=true} adds {@code skipDirs} to the defaults: both {@code node_modules}
     * (a default) and {@code generated} (configured) are skipped, so their secrets do not fail the build (#258).
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void default_and_extra_skip_dirs_project(final MavenExecutionResult result) {
        assertThat(result).isSuccessful();

        assertThat(result).out().info()
            .contains("Discovered 2 files...")
            .contains("SCAN RESULT : SUCCESS");
        assertThat(result).out().warn()
            .noneMatch(line -> line.contains("skipDirs replaces the default skip directories"));
    }

    /**
     * Verifies that a password and a token in a Maven {@code settings.xml}-style file are detected and fail the build,
     * while a {@code ${env...}} placeholder is not reported (issue #287).
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void xml_credentials_project(final MavenExecutionResult result) {
        assertThat(result).isFailure();

        final var settings = "/FacepalmMojoIT/xml_credentials_project/project/src/main/resources/settings.xml:";
        assertThat(result).out().error()
            .anyMatch(line -> line.startsWith("[Generic Password Assignment] ")
                && fixturePath(line).contains(settings + "7 "));
        assertThat(result).out().error()
            .anyMatch(line -> line.startsWith("[Generic API Key Assignment] ")
                && fixturePath(line).contains(settings + "19 "));
        assertThat(result).out().plain()
            .noneMatch(line -> line.contains(settings + "12 "));
        // Maven-encrypted values (Maven 3 and 4) are reported as warnings, not errors (#296).
        for (final var line : List.of("20 ", "21 ")) {
            assertThat(result).out().warn()
                .anyMatch(warning -> fixturePath(warning).contains(settings + line));
            assertThat(result).out().error()
                .noneMatch(error -> fixturePath(error).contains(settings + line));
        }

        assertThat(result).out().info()
            .contains("SCAN RESULT : FAILURE");
    }

    /**
     * Verifies that {@code -Dfacepalm.skip=true} skips the scan, so a private key that would fail the build passes
     * (issue #38).
     */
    @MavenTest
    @MavenGoal("verify")
    @SystemProperty(value = "facepalm.skip", content = "true")
    void skipped_project(final MavenExecutionResult result) {
        assertThat(result).isSuccessful();

        assertThat(result).out().info()
            .contains("Skipping Facepalm scan (facepalm.skip=true).")
            .noneMatch(line -> line.startsWith("SCAN RESULT"));
    }

    /**
     * Verifies inline suppression (#12): a {@code facepalm:ignore-next-line} marker above a private key suppresses it,
     * so the build passes, and a marker on a line without a finding is reported as an unused-suppression warning.
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void suppressed_project(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();

        assertThat(result).out().error().noneMatch(line -> line.startsWith("[Private Key Block] "));
        assertThat(result).out().warn()
            .anyMatch(line -> line.startsWith("[Unused Suppression] ") && fixturePath(line).contains(
                "/FacepalmMojoIT/suppressed_project/project/src/main/resources/application.properties:1"));
        assertThat(result).out().info()
            .contains(
                "1 findings suppressed by facepalm:ignore markers or .facepalmignore (finalSeverity SUPPRESSED in "
                    + "facepalm-findings.json).")
            .contains("SCAN RESULT : WARNINGS");

        final var findings = Files.readString(result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve("target/facepalm-findings.json"));
        assertThat(findings).contains("\"finalSeverity\" : \"SUPPRESSED\"");
    }

    /**
     * Verifies the {@code .facepalmignore} file (#315): a {@code path:line} entry suppresses a private key, so the
     * build passes, and an entry that matches nothing is reported as an unused-suppression warning at its line.
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void suppression_file_project(final MavenExecutionResult result) throws IOException {
        assertThat(result).isSuccessful();

        assertThat(result).out().error().noneMatch(line -> line.startsWith("[Private Key Block] "));
        assertThat(result).out().warn()
            .anyMatch(line -> line.startsWith("[Unused Suppression] ") && fixturePath(line).contains(
                "/FacepalmMojoIT/suppression_file_project/project/.facepalmignore:3"));
        assertThat(result).out().info()
            .contains("1 findings suppressed by facepalm:ignore markers or .facepalmignore (finalSeverity SUPPRESSED "
                + "in facepalm-findings.json).")
            .contains("SCAN RESULT : WARNINGS");

        final var findings = Files.readString(result.getMavenProjectResult().getTargetProjectDirectory()
            .resolve("target/facepalm-findings.json"));
        assertThat(findings).contains("\"finalSeverity\" : \"SUPPRESSED\"");
    }

    /**
     * Verifies that a PKCS#8 private key (no key type in the PEM label) is detected and fails the build (issue #45).
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void private_key_project(final MavenExecutionResult result) {
        assertThat(result).isFailure();

        // Full confidence: "FAKEKEYFORTESTS" in the key body is not the whole word "fake", so no mock context (#225).
        assertThat(result).out().error()
            .anyMatch(line -> line.startsWith("[Private Key Block] ") && line.endsWith(
                " - Score: 100.0 (R:100/C:100)"));
        assertThat(result).out().error()
            .anyMatch(line -> fixturePath(line).contains(
                "/FacepalmMojoIT/private_key_project/project/src/main/resources/server.key:1"));
        // The copy in target/classes is excluded by the default skipDirs (issue #61).
        assertThat(result).out().error()
            .noneMatch(line -> line.contains("/target/classes/server.key"));

        assertThat(result).out().info()
            .contains("SCAN RESULT : FAILURE");
    }

    /**
     * Verifies that an Azure Storage account key in a connection string is detected once, as such, and fails the build
     * (issue #224).
     */
    @MavenTest
    @MavenGoal("verify")
    @MavenVerbose
    void azure_storage_project(final MavenExecutionResult result) {
        assertThat(result).isFailure();

        assertThat(result).out().error()
            .anyMatch(line -> line.startsWith("[Azure Storage Account Key] ") && fixturePath(line).contains(
                "/FacepalmMojoIT/azure_storage_project/project/src/main/resources/application.properties:2"));
        assertThat(result).out().error()
            .noneMatch(line -> line.startsWith("[Azure OpenAI Key] "));

        assertThat(result).out().info()
            .contains("SCAN RESULT : FAILURE");
    }

    /**
     * Normalizes path separators of a log line, so path assertions are independent of the OS and of the folder the
     * repository is cloned into (issue #75).
     */
    private static String fixturePath(final String line) {
        return line.replace('\\', '/');
    }
}
