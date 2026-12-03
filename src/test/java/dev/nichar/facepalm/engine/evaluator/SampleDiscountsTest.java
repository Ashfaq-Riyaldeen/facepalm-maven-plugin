/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine.evaluator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.TestContainer;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.engine.ScannerEngine;
import dev.nichar.facepalm.engine.Severity;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Issue #387: commented-out samples, values under example keys and expired or unsigned JWTs get a confidence discount.
 * Discounts, not suppressions: a real secret in a comment still reports. Values are assembled at runtime, so this file
 * contains no literal token that secret scanners would flag.
 */
class SampleDiscountsTest {

    /**
     * Configuration with the default scoring.
     */
    private static final FacepalmConfig CONFIG = new FacepalmConfig();

    /**
     * Password of the generic assignments.
     */
    private static final String PASSWORD = "Zq8vLm3NpQ7rT2wX";

    /**
     * Signature part of the generated tokens.
     */
    private static final String SIGNATURE = "Qw3Er5Ty7Ui9Op2As4Df6Gh8Jk0Lz1Xc3Vb5Nm7";

    /**
     * Expiry far in the past: 2000-01-01.
     */
    private static final long PAST = 946_684_800L;

    /**
     * Expiry far in the future: 9999-12-31.
     */
    private static final long FUTURE = 253_402_300_799L;

    /**
     * The repro of the issue: the commented-out sample scores lower than the same URI on an uncommented line, which
     * stays ERROR (a discount on confidence cannot take a high-risk finding below ERROR before #389).
     */
    @Test
    void commented_out_uri_in_env_scores_lower_than_the_uncommented_one(@TempDir final Path tempDir)
            throws Exception {
        final var uri = "postgresql://appuser:" + "Zq8vLm3NpR7tXw2Y" + "@localhost:5432/app";
        final var commented = scan(tempDir.resolve("a"), ".env", "# Example: " + uri);
        final var plain = scan(tempDir.resolve("b"), ".env", "DATABASE_URL=" + uri);

        assertThat(commented).singleElement()
            .satisfies(f -> assertThat(f.getScoreHistory()).anyMatch(h -> h.startsWith("Commented-Out Line")));
        assertThat(plain).singleElement().satisfies(f -> {
            assertThat(f.getScoreHistory()).noneMatch(h -> h.startsWith("Commented-Out Line"));
            assertThat(severity(f)).isEqualTo(Severity.ERROR);
        });
        assertThat(score(commented.get(0))).isLessThan(score(plain.get(0)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
        "app.env           | #",
        ".env.local        | #",
        "app.properties    | #",
        "app.properties    | !",
        "config.yaml       | #",
        "deploy.sh         | #",
        "settings.ini      | ;",
        "App.java          | //",
        "App.java          | /*",
        "App.java          | ' *'",
        "app.ts            | //",
        "pom.xml           | <!--",
        "README.md         | <!--" })
    void a_line_starting_with_a_comment_marker_of_its_file_type_is_discounted(final String file,
                                                                              final String marker,
                                                                              @TempDir final Path tempDir)
            throws Exception {
        final var findings = scan(tempDir, file, "    " + marker + " password=" + PASSWORD);

        assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory()).anyMatch(h -> h.startsWith("Commented-Out Line")));
    }

    /**
     * A marker of another file type is no comment, and neither is a marker after the value.
     */
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
        "App.java          | '# password=" + PASSWORD + "'",
        "app.properties    | '// password=" + PASSWORD + "'",
        "config.yaml       | 'password: " + PASSWORD + " # rotated monthly'",
        "app.txt           | '# password=" + PASSWORD + "'" })
    void a_line_without_a_comment_marker_of_its_file_type_keeps_its_score(final String file,
                                                                          final String line,
                                                                          @TempDir final Path tempDir)
            throws Exception {
        final var findings = scan(tempDir, file, line);

        assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory()).noneMatch(h -> h.startsWith("Commented-Out Line")));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
        "openapi.yaml      | '      example: \"password=" + PASSWORD + "\"'",
        "openapi.yaml      | '        - examples: password=" + PASSWORD + "'",
        "action.yml        | '    default: password=" + PASSWORD + "'",
        "spec.json         | '  \"x-example\": \"password=" + PASSWORD + "\",'",
        "spec.json         | '{\"example\": \"password=" + PASSWORD + "\"}'" })
    void a_value_under_an_example_key_in_yaml_or_json_is_discounted(final String file,
                                                                    final String line,
                                                                    @TempDir final Path tempDir)
            throws Exception {
        final var findings = scan(tempDir, file, line);

        assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory()).anyMatch(h -> h.startsWith("Example Key")));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
        "openapi.yaml      | '      value: \"password=" + PASSWORD + "\"'",
        "app.properties    | 'example=password=" + PASSWORD + "'" })
    void other_keys_and_other_file_types_get_no_example_discount(final String file,
                                                                 final String line,
                                                                 @TempDir final Path tempDir)
            throws Exception {
        final var findings = scan(tempDir, file, line);

        assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory()).noneMatch(h -> h.startsWith("Example Key")));
    }

    /**
     * An OpenAPI example token that expired is discounted twice: as an example and as expired.
     */
    @Test
    void expired_jwt_in_an_openapi_example_is_discounted(@TempDir final Path tempDir) throws Exception {
        final var findings = scan(tempDir, "api/openapi.yaml", "      example: 'Bearer "
            + jwt("{\"alg\":\"HS256\",\"typ\":\"JWT\"}", "{\"sub\":\"1\",\"exp\":" + PAST + "}") + "'");

        assertThat(findings).singleElement().satisfies(f -> assertThat(f.getScoreHistory())
            .anyMatch(h -> h.startsWith("Expired JWT"))
            .anyMatch(h -> h.startsWith("Example Key")));
    }

    @Test
    void unsigned_jwt_is_discounted(@TempDir final Path tempDir) throws Exception {
        final var findings = scan(tempDir, "src/main/resources/application.properties",
            "auth.token=" + jwt("{\"alg\":\"none\"}", "{\"sub\":\"1\",\"exp\":" + FUTURE + "}"));

        assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory()).anyMatch(h -> h.startsWith("Unsigned JWT")));
    }

    /**
     * A token that has not expired, or has no expiry, keeps its score: it may be a live credential.
     */
    @Test
    void jwt_with_a_future_expiry_or_without_one_keeps_its_score(@TempDir final Path tempDir) throws Exception {
        final var header = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        final var future = scan(tempDir.resolve("future"), "src/main/resources/application.properties",
            "auth.token=" + jwt(header, "{\"sub\":\"1\",\"exp\":" + FUTURE + "}"));
        final var noExpiry = scan(tempDir.resolve("none"), "src/main/resources/application.properties",
            "auth.token=" + jwt(header, "{\"sub\":\"1\"}"));

        assertThat(List.of(future, noExpiry)).allSatisfy(findings -> assertThat(findings).isNotEmpty()
            .allSatisfy(f -> assertThat(f.getScoreHistory())
                .noneMatch(h -> h.startsWith("Expired JWT") || h.startsWith("Unsigned JWT"))));
    }

    @Test
    void claims_are_read_without_a_key() {
        final var expired = jwt("{\"alg\":\"HS256\"}", "{\"exp\":" + PAST + "}");

        assertThat(JsonWebToken.parse(expired)).hasValueSatisfying(t -> {
            assertThat(t.isExpiredAt(PAST + 1)).isTrue();
            assertThat(t.isExpiredAt(PAST)).isFalse();
            assertThat(t.isUnsigned()).isFalse();
        });
        assertThat(JsonWebToken.parse("Bearer " + expired)).isPresent();
        assertThat(JsonWebToken.parse(jwt("{\"alg\":\"NONE\"}", "{}"))).hasValueSatisfying(
            t -> assertThat(t.isUnsigned()).isTrue());
        assertThat(JsonWebToken.parse(jwt("{\"alg\":\"HS256\"}", "{\"exp\":\"soon\"}"))).hasValueSatisfying(
            t -> assertThat(t.isExpiredAt(Long.MAX_VALUE)).isFalse());
    }

    @Test
    void values_that_are_no_token_are_not_parsed() {
        assertThat(JsonWebToken.parse("eyJhbGciOiJIUzI1NiJ9." + SIGNATURE)).isEmpty();
        assertThat(JsonWebToken.parse("not.a.token")).isEmpty();
        assertThat(JsonWebToken.parse(jwt("{\"typ\":\"JWT\"}", "{}"))).isEmpty();
        assertThat(JsonWebToken.parse(jwt("[1]", "{}"))).isEmpty();
        // Over 16 KB the value is not decoded at all, even if it would be an unsigned token.
        assertThat(JsonWebToken.parse(jwt("{\"alg\":\"none\"}", "{\"pad\":\"" + "a".repeat(20_000) + "\"}")))
            .isEmpty();
    }

    private static String jwt(final String header, final String payload) {
        final var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + SIGNATURE;
    }

    private static List<Finding> scan(final Path tempDir, final String file, final String... lines) throws Exception {
        final var config = new FacepalmConfig();
        final var path = tempDir.resolve("project").resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, String.join("\n", lines) + "\n");
        config.getEngine().setThreads(1);
        return TestContainer.create(config).getInstance(ScannerEngine.class).scan(tempDir.resolve("project"));
    }

    private static double score(final Finding finding) {
        return finding.getNumericScore(CONFIG.getScoring());
    }

    private static Severity severity(final Finding finding) {
        return finding.getSeverity(CONFIG.getScoring());
    }
}
