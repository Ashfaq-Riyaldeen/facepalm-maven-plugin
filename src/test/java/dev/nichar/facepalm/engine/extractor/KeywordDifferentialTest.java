/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine.extractor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.TestContainer;
import dev.nichar.facepalm.config.PatternConfig;
import dev.nichar.facepalm.engine.FileContext;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.pattern.SecretPattern;
import dev.nichar.facepalm.pattern.SecretPatternRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class KeywordDifferentialTest {
    private final FacepalmConfig config = new FacepalmConfig();
    private final RegexSecretExtractor extractor = TestContainer.create(config).getInstance(RegexSecretExtractor.class);

    @Test
    void fixtures_sources_and_docs_have_identical_findings() throws Exception {
        for (final var root : List.of("src/test/resources-its", "src/main", "docs")) {
            try (final var paths = Files.walk(Path.of(root))) {
                for (final var path : paths.filter(Files::isRegularFile).toList()) {
                    compare(Files.readString(path));
                }
            }
        }
    }

    @Test
    void generated_mixed_case_unicode_and_custom_patterns_preserve_every_field() {
        final var custom = new ArrayList<SecretPattern>();
        for (int i = 0; i < 70; i++) {
            custom.add(new SecretPattern("Custom " + i, Pattern.compile("unique" + i + "=([A-Z]{8})"), 70, 80, false));
        }
        config.setPatterns(new PatternConfig(custom));
        final var random = new Random(444);
        for (int i = 0; i < 200; i++) {
            final var text = new StringBuilder("\u0130\u212a\u017f\ud83d\ude00");
            for (int c = 0; c < 80; c++) {
                text.append((char) random.nextInt(256));
            }
            text.append("\nunique69=ABCDEFGH\r\n");
            text.append(i % 2 == 0 ? "AWS_SECRET_KEY=" : "aws_secret_key=");
            text.append("Ab1/".repeat(10));
            text.append("\n<property name=apiKey value=").append("Ab1".repeat(6)).append("/>\n");
            compare(text.toString());
        }
        config.getPatterns().setDisabledPatterns(Set.of("AWS Secret Key"));
        compare("aws_secret_key=" + "Ab1/".repeat(10));
        assertThat(extract("unique69=ABCDEFGH", true)).hasSize(1);
    }

    @Test
    void keyword_free_lines_still_run_custom_and_multiline_detectors() {
        final var definitions = new ArrayList<SecretPattern>();
        definitions.add(new SecretPattern("Custom plain", Pattern.compile("unique=([A-Z]{8})"), 70, 80, false));
        definitions.add(new SecretPattern("Custom block", Pattern.compile("(?s)BEGIN.*?END"), 90, 95, true));
        config.setPatterns(new PatternConfig(definitions));
        config.getPatterns().setDisabledPatterns(SecretPatternRegistry.DEFAULT_PATTERNS
            .stream().map(SecretPattern::getName).collect(Collectors.toSet()));
        final var content = "unique=ABCDEFGH\nBEGIN\nplain content\nEND";
        compare(content);
        assertThat(extract(content, true)).hasSize(2);
    }

    private void compare(final String content) {
        assertThat(extract(content, true)).usingRecursiveComparison().isEqualTo(extract(content, false));
    }

    private List<Finding> extract(final String content, final boolean filter) {
        return extractor.extract(new FileContext(Path.of("fixture.properties"), content,
            Arrays.asList(content.split("\\R"))), filter);
    }
}
