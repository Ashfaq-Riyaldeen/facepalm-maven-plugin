/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.report;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.experimental.UtilityClass;

/** Validates report selection at the Maven and CLI configuration boundaries. */
@UtilityClass
public class ReportFormats {
    /** Returns normalized, validated formats, using JSON for an absent or empty selection. */
    public static Set<String> normalize(final Set<String> formats) {
        if (formats == null || formats.isEmpty()) {
            return Set.of("json");
        }
        final var normalized = formats.stream().map(String::strip).filter(value -> !value.isEmpty())
            .map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        for (final var format : normalized) {
            if (!Set.of("json", "html", "sarif").contains(format)) {
                throw new IllegalArgumentException("Unsupported report format '" + format
                    + "'; expected json, html, sarif");
            }
        }
        return normalized.isEmpty() ? Set.of("json") : Set.copyOf(normalized);
    }
}
