/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Parsing of {@code git diff --cached --raw -z} and the errors of {@link StagedFiles} (#236).
 *
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#fr-03">FR-03</a>
 */
class StagedFilesTest {

    /**
     * Staged blob id used in the parsed output.
     */
    private static final String BLOB = "a".repeat(40);

    /**
     * Number of files staged by the tests that read through Git: enough that two processes per file would show.
     */
    private static final int STAGED_FILES = 20;

    @Test
    void parses_paths_with_spaces_and_skips_submodules(@TempDir final Path root) {
        final var zero = "0".repeat(40);
        final var raw = ":000000 100644 " + zero + " " + BLOB + " A\0my dir/server key.pem\0"
            + ":100644 100644 " + zero + " " + BLOB + " M\0app.properties\0"
            + ":160000 160000 " + zero + " " + BLOB + " M\0vendor/lib\0";

        final var blobs = StagedFiles.parse(root, raw);

        assertThat(blobs).containsOnlyKeys(root.resolve("my dir/server key.pem"), root.resolve("app.properties"));
        assertThat(blobs).containsValue(BLOB);
    }

    @Test
    void nothing_staged_is_an_empty_list(@TempDir final Path root) {
        assertThat(StagedFiles.parse(root, "")).isEmpty();
    }

    @Test
    void git_not_on_the_path_is_a_clear_error(@TempDir final Path root) {
        assertThatThrownBy(() -> StagedFiles.of(root, "facepalm-no-such-git"))
            .isInstanceOf(IOException.class)
            .hasMessageStartingWith("--staged needs git on the PATH");
    }

    /**
     * Sizes and contents of every staged file come from a constant number of Git processes, not two per file (#436).
     * A wrapper script logs every Git invocation; it needs a POSIX shell.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void reads_every_staged_file_with_a_constant_number_of_git_processes(@TempDir final Path root,
                                                                         @TempDir final Path bin) throws Exception {
        final var git = requireGit();
        final var expected = stage(git, root, STAGED_FILES);
        final var log = bin.resolve("calls.log");
        final var wrapper = bin.resolve("git");
        Files.writeString(wrapper, "#!/bin/sh\necho \"$1 $2 $3 $4\" >> '" + log + "'\nexec '" + git + "' \"$@\"\n");
        assertThat(wrapper.toFile().setExecutable(true)).isTrue();

        try (var staged = StagedFiles.of(root, wrapper.toString())) {
            for (final var path : staged.paths()) {
                assertThat(staged.size(path)).isEqualTo(expected.get(path).length);
                assertThat(staged.read(path)).isEqualTo(expected.get(path));
            }
        }

        // rev-parse, diff, cat-file --batch-check and cat-file --batch: four, whatever the number of files.
        assertThat(Files.readAllLines(log)).hasSizeLessThanOrEqualTo(4);
    }

    /**
     * The scan reads files from several threads; every thread gets the content of the file it asked for.
     */
    @Test
    void concurrent_reads_return_the_staged_content(@TempDir final Path root) throws Exception {
        final var git = requireGit();
        final var expected = stage(git, root, STAGED_FILES);
        // The working copy differs from the index: the staged content must be returned.
        for (final var path : expected.keySet()) {
            Files.writeString(path, "working copy\n");
        }

        try (var staged = StagedFiles.of(root, git.toString())) {
            final var pool = Executors.newFixedThreadPool(4);
            try {
                final var reads = new ArrayList<Future<byte[]>>();
                for (final var path : staged.paths()) {
                    reads.add(pool.submit(() -> staged.read(path)));
                }
                for (int i = 0; i < reads.size(); i++) {
                    assertThat(reads.get(i).get()).isEqualTo(expected.get(staged.paths().get(i)));
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void reading_a_file_that_is_not_staged_is_an_error(@TempDir final Path root) throws Exception {
        final var git = requireGit();
        stage(git, root, 1);

        try (var staged = StagedFiles.of(root, git.toString())) {
            assertThatThrownBy(() -> staged.read(root.resolve("unknown.txt")))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("Not staged");
        }
    }

    /**
     * Initializes a repository in the directory and stages {@code count} files of different sizes, one of them empty
     * and one with a path containing spaces. Returns the staged content by absolute path.
     */
    private static Map<Path, byte[]> stage(final Path git, final Path root, final int count) throws Exception {
        run(git, root, "init", "-q");
        final Map<Path, byte[]> files = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            final var path = root.resolve(i == 1 ? "dir with spaces/file " + i + ".txt" : "file" + i + ".txt");
            final var content = ("line " + i + "\n").repeat(i * 37).getBytes(StandardCharsets.UTF_8);
            Files.createDirectories(path.getParent());
            Files.write(path, content);
            files.put(path, content);
        }
        run(git, root, "add", "-A");
        return files;
    }

    private static void run(final Path git, final Path root, final String... args) throws Exception {
        final var command = new ArrayList<>(List.of(git.toString(), "-c", "core.autocrlf=false"));
        command.addAll(List.of(args));
        final var process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        final var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("git %s: %s", String.join(" ", args), out).isZero();
    }

    /**
     * The absolute path of {@code git} on the {@code PATH}; skips the test when there is none.
     */
    private static Path requireGit() {
        final var path = System.getenv("PATH");
        if (path != null) {
            for (final var dir : path.split(File.pathSeparator)) {
                for (final var name : List.of("git", "git.exe")) {
                    final var candidate = Path.of(dir, name).toAbsolutePath();
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        assumeTrue(false, "git is not on the PATH");
        return null;
    }
}
