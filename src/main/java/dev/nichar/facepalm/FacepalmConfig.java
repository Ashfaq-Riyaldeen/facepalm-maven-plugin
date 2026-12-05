/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import dev.nichar.facepalm.config.EngineConfig;
import dev.nichar.facepalm.config.EvaluatorConfig;
import dev.nichar.facepalm.config.PatternConfig;
import dev.nichar.facepalm.config.PostProcessorConfig;
import dev.nichar.facepalm.config.ScoringConfig;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Root configuration object for the Facepalm plugin.
 * Aggregates engine, scoring, and heuristic settings into a single hierarchy.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class FacepalmConfig {

    /**
     * Settings for engine execution and file filtering.
     */
    private EngineConfig engine = new EngineConfig();

    /**
     * Rules for scoring findings and failing the build.
     */
    private ScoringConfig scoring = new ScoringConfig();

    /**
     * Heuristics for validating and weighting discovered secrets.
     */
    private EvaluatorConfig evaluators = new EvaluatorConfig();

    /**
     * Logic for noise reduction and post-scan analysis.
     */
    private PostProcessorConfig postProcessing = new PostProcessorConfig();

    /**
     * Definitions for regex-based secret detection.
     */
    private PatternConfig patterns = new PatternConfig();

    /** Selected finding report formats; JSON preserves the historical default. */
    private Set<String> formats = Set.of("json");

    /** Preserves the configuration constructor used before report selection was added. */
    public FacepalmConfig(final EngineConfig engine,
                          final ScoringConfig scoring,
                          final EvaluatorConfig evaluators,
                          final PostProcessorConfig postProcessing,
                          final PatternConfig patterns) {
        this(engine, scoring, evaluators, postProcessing, patterns, Set.of("json"));
    }

}
