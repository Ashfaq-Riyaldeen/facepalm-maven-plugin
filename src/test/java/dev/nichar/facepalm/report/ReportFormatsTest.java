/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.nichar.facepalm.FacepalmConfig;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ReportFormatsTest {
    @Test
    void normalize_defaults_and_validate_at_configuration_boundary() {
        assertThat(ReportFormats.normalize(null)).containsExactly("json");
        assertThat(ReportFormats.normalize(Set.of())).containsExactly("json");
        assertThat(ReportFormats.normalize(Set.of(" "))).containsExactly("json");
        assertThat(ReportFormats.normalize(Set.of(" HTML ", "html", "SARIF")))
            .containsExactlyInAnyOrder("html", "sarif");
        assertThrows(IllegalArgumentException.class, () -> ReportFormats.normalize(Set.of("xml")));
    }

    @Test
    void plain_configuration_access_has_no_validation_side_effects() {
        final var first = new FacepalmConfig();
        final var second = new FacepalmConfig();
        first.setFormats(Set.of("xml"));
        second.setFormats(Set.of("xml"));
        assertThat(first.getFormats()).containsExactly("xml");
        assertDoesNotThrow(first::toString);
        assertDoesNotThrow(first::hashCode);
        assertThat(first).isEqualTo(second);
    }
}
