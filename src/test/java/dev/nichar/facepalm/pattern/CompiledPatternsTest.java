/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class CompiledPatternsTest {

    @Test
    void overflow_patterns_fall_back_instead_of_reusing_bits() {
        final var builtin = SecretPatternRegistry.DEFAULT_PATTERNS.get(0);
        final var patterns = CompiledPatterns.of(Collections.nCopies(65, builtin));
        assertThat(patterns.mask(63)).isEqualTo(Long.MIN_VALUE);
        assertThat(patterns.mask(64)).isZero();
        assertThat(patterns.candidates("AKIA")).isEqualTo(-1L);
    }

    @Test
    void overlapping_keywords_inherit_suffix_hits_and_reset_at_unicode() {
        final var patterns = CompiledPatterns.of(SecretPatternRegistry.DEFAULT_PATTERNS);
        for (int i = 0; i < patterns.size(); i++) {
            final var pattern = patterns.get(i);
            if (pattern.isMultiLine()) {
                continue;
            }
            for (final var keyword : SecretPatternRegistry.KEYWORDS.get(pattern.getName())) {
                // "gsk_" also contains Twilio's "sk"; several detectors share "sk-".
                final var input = "\u0130\ud83d\ude00" + keyword.toUpperCase(Locale.ROOT) + keyword;
                assertThat(patterns.candidates(input) & patterns.mask(i)).isNotZero();
            }
        }
        assertThat(patterns.candidates("")).isZero();
        assertThat(patterns.candidates("a\u0130kia")).isZero();
        final var groq = patterns.stream().filter(p -> p.getName().equals("Groq API Key")).findFirst().orElseThrow();
        final var twilio = patterns.stream().filter(p -> p.getName().equals("Twilio API Key")).findFirst()
            .orElseThrow();
        final long expected = patterns.mask(patterns.indexOf(groq)) | patterns.mask(patterns.indexOf(twilio));
        assertThat(patterns.candidates("gsk_")).isEqualTo(expected);
    }

    @Test
    void snapshots_are_immutable_and_untrusted_definitions_always_run() {
        final var original = SecretPatternRegistry.DEFAULT_PATTERNS.get(0);
        final var impostor = new SecretPattern(original.getName(), Pattern.compile("different"), 90, 95, false);
        final var patterns = CompiledPatterns.of(List.of(impostor));
        assertThat(patterns.mask(0)).isZero();
        assertThat(CompiledPatterns.of(patterns)).isSameAs(patterns);
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(patterns::clear);
    }
}
