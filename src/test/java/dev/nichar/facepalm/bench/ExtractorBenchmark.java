/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.bench;

import dev.nichar.facepalm.engine.FileContext;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.engine.extractor.RegexSecretExtractor;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * {@link RegexSecretExtractor} on a 200-line configuration file: matching, snippet masking and deduplication.
 * {@link #extract()} reads lines dense with the words patterns look for; {@link #extractSparse()} reads lines without
 * them, as most real code is (#440).
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ExtractorBenchmark {

    /**
     * Lines of the extracted file.
     */
    private static final int LINES = 200;

    /**
     * Extractor wired by the real container.
     */
    private RegexSecretExtractor extractor;

    /**
     * File to extract from.
     */
    private FileContext file;

    /**
     * File of keyword-sparse lines to extract from.
     */
    private FileContext sparseFile;

    @Setup
    public void setUp() {
        extractor = BenchSupport.container(BenchSupport.config()).getInstance(RegexSecretExtractor.class);
        file = BenchSupport.fileContext(BenchSupport.fileLines(LINES, 1));
        sparseFile = BenchSupport.fileContext(BenchSupport.sparseFileLines(LINES, 1));
    }

    @Benchmark
    public List<Finding> extract() {
        return extractor.extract(file);
    }

    @Benchmark
    public List<Finding> extractSparse() {
        return extractor.extract(sparseFile);
    }
}
