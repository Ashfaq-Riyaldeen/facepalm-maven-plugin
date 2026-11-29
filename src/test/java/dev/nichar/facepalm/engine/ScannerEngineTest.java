/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.TestContainer;
import dev.nichar.facepalm.config.EngineConfig;
import dev.nichar.facepalm.engine.evaluator.FindingEvaluator;
import dev.nichar.facepalm.engine.extractor.SecretExtractor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies file discovery, filtering, scan statistics, and failure handling.
 *
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#fr-02">FR-02</a>
 * @see <a href=
 * "https://github.com/nikolas-charalambidis/facepalm-maven-plugin/blob/master/docs/requirements.md#nfr-04">NFR-04</a>
 */
class ScannerEngineTest {

    /**
     * Dotfiles and dot-directories (.env, .aws/credentials) are the most common place for leaked secrets
     * and must be scanned.
     */
    @Test
    void scan_scans_dotfiles_and_dot_directories(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root.resolve(".aws"));
        Files.writeString(root.resolve(".env"), "AWS_SECRET_KEY=abc");
        Files.writeString(root.resolve(".aws/credentials"), "aws_secret_access_key=abc");

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(2L, scanner.getStats().getFilesScanned().sum());
        // Issue #244: the scanned bytes feed the throughput.
        Assertions.assertEquals(18L + 25L, scanner.getStats().getBytesScanned().sum());
    }

    @Test
    void scan_excludes_default_skip_dirs_inside_root(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root.resolve(".git"));
        Files.createDirectories(root.resolve("target/classes"));
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve(".git/config"), "[core]");
        Files.writeString(root.resolve("target/classes/app.properties"), "token=abc123");
        Files.writeString(root.resolve("src/app.properties"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        // Excluded directories are not entered, so their files are neither discovered nor scanned.
        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
        Assertions.assertEquals(1L, scanner.getStats().getFilesDiscovered().sum());
    }

    /**
     * Directories above the scan root must not exclude anything, e.g. a checkout under /build/... or .../out/....
     */
    @Test
    void scan_ignores_skip_dirs_outside_scan_root(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("build").resolve("out").resolve("project");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.properties"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
        Assertions.assertEquals(0L, excluded(scanner, ExclusionReason.REGEX_MATCH));
    }

    /**
     * A project inside a dot-directory (e.g. ~/.dotfiles) must be scanned.
     */
    @Test
    void scan_scans_root_inside_dot_directory(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve(".dotfiles");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.properties"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * skipDirs names only exclude directories, not files with the same name.
     */
    @Test
    void scan_does_not_exclude_files_named_like_skip_dirs(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.writeString(root.resolve("build"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * An unreadable directory must be skipped with a warning instead of aborting the whole scan (issue #64).
     */
    @Test
    void scan_continues_past_unreadable_directory(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        final Path locked = root.resolve("pgdata");
        Files.createDirectories(locked);
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.properties"), "token=abc123");
        Assumptions.assumeTrue(locked.toFile().setReadable(false, false), "Cannot change permissions");
        try {
            Assumptions.assumeFalse(Files.isReadable(locked), "Running with privileges that ignore permissions");

            final ScannerEngine scanner = scannerWithMinimalContext();
            final var outcome = scanner.scanWithFailures(root, null);

            Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
            Assertions.assertEquals(1L, excluded(scanner, ExclusionReason.IO_ERROR));
            Assertions.assertEquals(Set.of(locked), outcome.failedPaths());
        } finally {
            locked.toFile().setReadable(true, false);
        }
    }

    /**
     * Directories in skipDirs are not entered at all, so an unreadable excluded directory causes no error.
     */
    @Test
    void scan_does_not_enter_skip_dirs(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        final Path locked = root.resolve("node_modules");
        Files.createDirectories(locked);
        Files.writeString(locked.resolve("lib.js"), "token=abc123");
        Assumptions.assumeTrue(locked.toFile().setReadable(false, false), "Cannot change permissions");
        try {
            final ScannerEngine scanner = scannerWithMinimalContext();
            scanner.scan(root);

            Assertions.assertEquals(0L, scanner.getStats().getFilesScanned().sum());
            Assertions.assertEquals(0L, excluded(scanner, ExclusionReason.IO_ERROR));
        } finally {
            locked.toFile().setReadable(true, false);
        }
    }

    /**
     * A failure while analysing one file is reported and counted; findings of other files are kept (issue #69).
     */
    @Test
    void scan_keeps_other_findings_when_one_file_fails(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.writeString(root.resolve("good.properties"), "token=abc123");
        Files.writeString(root.resolve("bad.properties"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        final SecretExtractor extractor = context -> List.of(Finding.builder()
            .patternName("Test")
            .deduplicationHash(context.getPath().toString())
            .secretValue("abc123")
            .context(context)
            .build());
        final FindingEvaluator failing = (finding, context) -> {
            if (context.getPath().endsWith("bad.properties")) {
                throw new IllegalStateException("boom");
            }
        };
        setField(scanner, "extractors", List.of(extractor));
        setField(scanner, "evaluators", List.of(failing));

        final List<Finding> findings = scanner.scan(root);

        Assertions.assertEquals(1, findings.size());
        Assertions.assertTrue(findings.get(0).getContext().getPath().endsWith("good.properties"));
        Assertions.assertEquals(1L, excluded(scanner, ExclusionReason.PROCESSING_ERROR));
    }

    @Test
    void scan_records_a_file_that_disappears_after_discovery(@TempDir final Path root) throws Exception {
        final var first = Files.writeString(root.resolve("first.txt"), "hello");
        final var second = Files.writeString(root.resolve("second.txt"), "hello");
        final ScannerEngine scanner = scannerWithMinimalContext();
        final SecretExtractor removesNextFile = file -> {
            // One worker runs both tasks after discovery and size checks. Remove whichever file it visits second.
            try {
                Files.delete(file.getPath().equals(first) ? second : first);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return List.of();
        };
        setField(scanner, "extractors", List.of(removesNextFile));

        final var outcome = scanner.scanWithFailures(root, null);

        Assertions.assertEquals(Set.of(Files.exists(first) ? second : first), outcome.failedPaths());
        Assertions.assertEquals(1L, excluded(scanner, ExclusionReason.IO_ERROR));
        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * Under a Turkish default locale, "LOGO.GIF".toLowerCase() is "logo.gıf" (dotless i), which escaped the binary
     * filter (issue #68).
     */
    @Test
    void binary_filter_is_locale_independent(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.writeString(root.resolve("LOGO.GIF"), "GIF89a");

        final Locale original = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            final ScannerEngine scanner = scannerWithMinimalContext();
            scanner.scan(root);

            Assertions.assertEquals(1L, excluded(scanner, ExclusionReason.BINARY_FILE));
            Assertions.assertEquals(0L, scanner.getStats().getFilesScanned().sum());
        } finally {
            Locale.setDefault(original);
        }
    }

    /**
     * Issue #227: the file name was lower-cased before matching, so a user regex with upper-case letters never
     * matched. The regex now matches the original name case-insensitively, and the default still skips upper-case
     * extensions.
     */
    @Test
    void binary_filter_matches_user_regex_with_upper_case(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.writeString(root.resolve("Form1.Designer.cs"), "token=abc123");
        Files.writeString(root.resolve("logo.png"), "PNG");
        Files.writeString(root.resolve("Form1.cs"), "token=abc123");

        final ScannerEngine scanner = scannerWithMinimalContext();
        getEngineConfig(scanner).setSkipBinaryRegex(".*\\.Designer\\.cs|.*\\.PNG$");
        scanner.scan(root);

        Assertions.assertEquals(2L, excluded(scanner, ExclusionReason.BINARY_FILE));
        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * Issue #227: {@code -Dthreads=0} failed with a bare {@code IllegalArgumentException} that did not name the
     * parameter.
     */
    @Test
    void scan_fails_when_threads_is_not_positive(@TempDir final Path tempDir) throws Exception {
        final Path root = Files.createDirectories(tempDir.resolve("project"));
        final ScannerEngine scanner = scannerWithMinimalContext();
        getEngineConfig(scanner).setThreads(0);

        final var e = Assertions.assertThrows(IllegalArgumentException.class, () -> scanner.scan(root));
        Assertions.assertEquals("threads must be at least 1, but was 0", e.getMessage());
    }

    /**
     * Issue #219: a single NUL byte made a text file binary, so its secrets were skipped silently while the file was
     * counted as scanned.
     */
    @Test
    void scan_detects_secret_in_text_file_with_nul_byte(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.write(root.resolve("nul.properties"),
            ("github.token=ghp_" + "Ab".repeat(18) + "\n\0\n").getBytes(StandardCharsets.UTF_8));

        final ScannerEngine scanner = TestContainer.create(new FacepalmConfig()).getInstance(ScannerEngine.class);
        final List<Finding> findings = scanner.scan(root);

        Assertions.assertFalse(findings.isEmpty());
        Assertions.assertEquals(1L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * Issue #219: content skipped as binary counts as excluded, not as scanned.
     */
    @Test
    void scan_counts_binary_content_as_excluded(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        final var binary = new byte[1024];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) (i % 7 == 0 ? 'x' : i % 32);
        }
        Files.write(root.resolve("blob.dat"), binary);

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(0L, scanner.getStats().getFilesScanned().sum());
        Assertions.assertEquals(1L, excluded(scanner, ExclusionReason.BINARY_FILE));
    }

    /**
     * Issue #219: a mistyped root scanned nothing and passed the build.
     */
    @Test
    void scan_fails_when_root_is_missing(@TempDir final Path tempDir) throws Exception {
        final ScannerEngine scanner = scannerWithMinimalContext();

        final var e = Assertions.assertThrows(NoSuchFileException.class, () -> scanner.scan(tempDir.resolve("srcc")));
        Assertions.assertTrue(e.getMessage().contains("Scan root does not exist"), e.getMessage());
    }

    @Test
    void scan_fails_when_root_is_a_file(@TempDir final Path tempDir) throws Exception {
        final Path file = Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        final ScannerEngine scanner = scannerWithMinimalContext();

        Assertions.assertThrows(NotDirectoryException.class, () -> scanner.scan(file));
    }

    @Test
    void scan_fails_when_root_is_unreadable(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Assumptions.assumeTrue(root.toFile().setReadable(false, false), "Cannot change permissions");
        try {
            Assumptions.assumeFalse(Files.isReadable(root), "Running with privileges that ignore permissions");
            final ScannerEngine scanner = scannerWithMinimalContext();

            Assertions.assertThrows(AccessDeniedException.class, () -> scanner.scan(root));
        } finally {
            root.toFile().setReadable(true, false);
        }
    }

    /**
     * Issue #226: source packages named like build output (com/acme/build, com/acme/out) were never scanned, because
     * the default skipDirs matched these names at any depth.
     */
    @Test
    void scan_scans_source_packages_named_like_build_output(@TempDir final Path tempDir) throws Exception {
        final Path root = tempDir.resolve("project");
        Files.writeString(Files.createDirectories(root).resolve("pom.xml"), "<project/>");
        for (final var name : List.of("build", "out", "target", "dist")) {
            final Path pkg = Files.createDirectories(root.resolve("src/main/java/com/acme").resolve(name));
            Files.writeString(pkg.resolve("Cfg.java"), "class Cfg {}");
        }

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        Assertions.assertEquals(5L, scanner.getStats().getFilesScanned().sum());
    }

    /**
     * Issue #226: build output stays excluded directly under the scan root and under every module root (a directory
     * with a build descriptor), while VCS, IDE and tool directories stay excluded at any depth.
     */
    @Test
    void scan_excludes_build_output_of_modules_and_tool_dirs_at_any_depth(@TempDir final Path tempDir)
            throws Exception {
        final Path root = tempDir.resolve("project");
        Files.createDirectories(root);
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        for (final var module : List.of("core", "web")) {
            Files.createDirectories(root.resolve(module));
        }
        Files.writeString(root.resolve("core/pom.xml"), "<project/>");
        Files.writeString(root.resolve("web/package.json"), "{}");
        for (final var dir : List.of("target", "core/target/classes", "web/dist", "web/build",
            "web/src/node_modules/lib", "core/src/.idea")) {
            Files.writeString(Files.createDirectories(root.resolve(dir)).resolve("app.properties"), "token=abc123");
        }

        final ScannerEngine scanner = scannerWithMinimalContext();
        scanner.scan(root);

        // Only the three build descriptors are scanned.
        Assertions.assertEquals(3L, scanner.getStats().getFilesScanned().sum());
    }

    @Test
    void reactor_exclusions_prune_exact_module_subtrees(@TempDir final Path root) throws Exception {
        Files.createDirectories(root.resolve("module/nested"));
        Files.createDirectories(root.resolve("other/module"));
        Files.writeString(root.resolve("module/nested/file.properties"), "data");
        Files.writeString(root.resolve("other/module/file.properties"), "data");
        Files.writeString(root.resolve("root.properties"), "data");
        final var scanner = scannerWithMinimalContext();
        getEngineConfig(scanner).setExcludedModuleDirectories(Set.of(root.resolve("module")));
        scanner.scan(root);
        Assertions.assertEquals(2L, scanner.getStats().getFilesScanned().sum());
        Assertions.assertEquals(2L, scanner.getStats().getFilesDiscovered().sum());
    }

    private static long excluded(final ScannerEngine scanner, final ExclusionReason reason) {
        return scanner.getStats().getExclusionBreakdown().getOrDefault(reason, new LongAdder()).sum();
    }

    /**
     * Engine wired by the real container (so new dependencies are injected), with an empty pipeline: these tests
     * cover discovery and exclusions only.
     */
    private ScannerEngine scannerWithMinimalContext() throws Exception {
        final FacepalmConfig config = new FacepalmConfig();
        final EngineConfig engine = new EngineConfig();
        engine.setThreads(1);
        config.setEngine(engine);
        final ScannerEngine scanner = TestContainer.create(config).getInstance(ScannerEngine.class);
        setField(scanner, "extractors", List.of());
        setField(scanner, "evaluators", List.of());
        setField(scanner, "fileProcessors", List.of());
        return scanner;
    }

    private static EngineConfig getEngineConfig(final ScannerEngine scanner) throws ReflectiveOperationException {
        final Field field = ScannerEngine.class.getDeclaredField("context");
        field.setAccessible(true);
        return ((FacepalmConfig) field.get(scanner)).getEngine();
    }

    private static void setField(final Object instance, final String fieldName, final Object value)
            throws ReflectiveOperationException {
        final Field field = instance.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(instance, value);
    }
}
