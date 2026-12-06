/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.nichar.facepalm.config.PatternConfig;
import dev.nichar.facepalm.pattern.SecretPatternRegistry;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies Maven goal configuration validation, skipping, and failure reporting.
 *
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#fr-06">FR-06</a>
 */
class FacepalmMojoTest {

    @Test
    void invalid_formats_fail_before_scanning() throws Exception {
        final var mojo = new FacepalmMojo();
        set(mojo, "formats", Set.of("xml"));
        set(mojo, "baseDir", new File("."));
        final var failure = assertThrows(MojoExecutionException.class, mojo::execute);
        assertTrue(failure.getMessage().contains("Unsupported report format"));
    }

    /**
     * Issue #72: the build error said "Unknown exception" and hid the cause.
     */
    @Test
    void execution_failure_states_the_cause() {
        final var cause = new IOException("Permission denied: target/facepalm-findings.json");

        final var failure = FacepalmMojo.executionFailure(cause);

        assertEquals("Facepalm scan failed: Permission denied: target/facepalm-findings.json", failure.getMessage());
        assertSame(cause, failure.getCause());
    }

    @Test
    void execution_failure_states_an_invalid_regex() {
        PatternSyntaxException cause = null;
        try {
            Pattern.compile("[");
        } catch (PatternSyntaxException e) {
            cause = e;
        }

        assertEquals("Facepalm scan failed: " + cause.getMessage(),
            FacepalmMojo.executionFailure(cause).getMessage());
    }

    /**
     * Issue #277: an empty {@code <patterns><overrides/>} scanned with zero patterns and passed every build.
     */
    @Test
    void empty_and_absent_pattern_overrides_pass() {
        assertDoesNotThrow(() -> FacepalmMojo.validatePatterns(new PatternConfig(List.of())));
        assertDoesNotThrow(() -> FacepalmMojo.validatePatterns(new PatternConfig()));
        assertDoesNotThrow(() -> FacepalmMojo.validatePatterns(null));
    }

    /**
     * Issue #277: outside the Mojo (CLI, tests), an empty list still scans with the built-in patterns.
     */
    @Test
    void empty_pattern_overrides_fall_back_to_the_defaults() {
        assertEquals(SecretPatternRegistry.DEFAULT_PATTERNS, new PatternConfig(List.of()).getOverrides());
        assertEquals(SecretPatternRegistry.DEFAULT_PATTERNS, new PatternConfig().getOverrides());
    }

    @Test
    void execution_failure_falls_back_to_the_exception_type() {
        assertEquals("Facepalm scan failed: java.lang.NullPointerException",
            FacepalmMojo.executionFailure(new NullPointerException()).getMessage());
    }

    /**
     * Issue #38: {@code facepalm.skip} skips the scan before any configuration is checked or the engine starts.
     */
    @Test
    void skip_returns_before_scanning() throws Exception {
        final var messages = new ArrayList<String>();
        final var mojo = new FacepalmMojo();
        mojo.setLog(new SystemStreamLog() {

            @Override
            public void info(final CharSequence content) {
                messages.add(content.toString());
            }
        });
        set(mojo, "skip", true);
        // The plugin descriptor is not set, so execution would fail if the scan ran.
        set(mojo, "patterns", new PatternConfig(List.of()));

        assertDoesNotThrow(mojo::execute);
        assertEquals(List.of("Skipping Facepalm scan (facepalm.skip=true)."), messages);
    }

    @Test
    void invalid_patterns_are_wrapped_as_configuration_failures() {
        final var patterns = new PatternConfig();
        patterns.setDisabledPatterns(Set.of("Unknown"));
        final var failure = assertThrows(MojoExecutionException.class,
            () -> FacepalmMojo.validatePatterns(patterns));
        assertTrue(failure.getMessage().contains("Unknown disabled pattern"));
    }

    @Test
    void sarif_paths_use_git_root_for_partial_and_nested_projects(@TempDir final Path repository)
            throws IOException {
        Files.createDirectory(repository.resolve(".git"));
        final var first = Files.createDirectories(repository.resolve("project/first"));
        final var second = Files.createDirectories(repository.resolve("project/second"));
        assertEquals(repository, FacepalmMojo.sarifRoot(first, first));
        assertEquals(repository, FacepalmMojo.sarifRoot(second, first));
        assertEquals(repository, FacepalmMojo.sarifRoot(repository, first));
    }

    @Test
    void sarif_paths_use_nearest_worktree_marker(@TempDir final Path repository) throws IOException {
        Files.createDirectory(repository.resolve(".git"));
        final var worktree = Files.createDirectory(repository.resolve("worktree"));
        Files.writeString(worktree.resolve(".git"), "gitdir: metadata-need-not-be-readable");
        final var module = Files.createDirectories(worktree.resolve("project/module"));
        assertEquals(worktree, FacepalmMojo.sarifRoot(module, repository));
    }

    @Test
    void sarif_paths_retain_current_base_without_git(@TempDir final Path root) throws IOException {
        final var module = Files.createDirectory(root.resolve("module"));
        assertEquals(root, FacepalmMojo.sarifRoot(module, root));
        assertEquals(module, FacepalmMojo.sarifRoot(module, module));
    }

    private static void set(final Object target, final String name, final Object value)
            throws ReflectiveOperationException {
        final Field field = FacepalmMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
