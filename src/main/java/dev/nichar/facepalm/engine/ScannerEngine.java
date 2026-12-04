/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.config.EngineConfig;
import dev.nichar.facepalm.engine.evaluator.FindingEvaluator;
import dev.nichar.facepalm.engine.extractor.SecretExtractor;
import dev.nichar.facepalm.engine.postprocessor.FileFindingsPostProcessor;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import lombok.Getter;

/**
 * Concurrent engine for file discovery and secret extraction.
 * Orchestrates the parallel execution of the scanning pipeline across the project tree.
 */
@Named
@Singleton
public class ScannerEngine {

    /**
     * File name of Git ignore rules, loaded while walking the project.
     */
    private static final String GITIGNORE = ".gitignore";

    /**
     * Warning logged when {@code skipDirs} replaces the default skip directories because {@code useDefaultSkipDirs}
     * is not set (#258).
     */
    static final String SKIP_DIRS_DEPRECATION = "skipDirs replaces the default skip directories. Set "
        + "useDefaultSkipDirs explicitly: true adds skipDirs to the defaults, false keeps only skipDirs. In 2.0.0 "
        + "skipDirs adds to the defaults.";

    /**
     * Build descriptors that make a directory a module root, under which build output directories are skipped.
     */
    private static final List<String> MODULE_DESCRIPTORS = List.of("pom.xml", "build.gradle", "build.gradle.kts",
        "package.json");

    private final FacepalmLog log;

    @Inject
    private FacepalmConfig context;

    @Inject
    private GitIgnoreService gitIgnoreService;

    @Inject
    private List<SecretExtractor> extractors;

    @Inject
    private List<FindingEvaluator> evaluators;

    @Inject
    private List<FileFindingsPostProcessor> fileProcessors;

    @Inject
    private InlineSuppressor inlineSuppressor;

    @Inject
    private SuppressionFile suppressionFile;

    @Getter
    private final ScanStatistics stats = new ScanStatistics();

    @Inject
    public ScannerEngine(@Nullable final FacepalmLog log) {
        this.log = log != null ? log : FacepalmLog.console(false);
    }

    /**
     * Traverses the project root and executes parallel scans on qualified files.
     *
     * @param root Project directory to scan.
     * @return List of identified findings.
     * @throws IOException if the root is not a readable directory: a scan that cannot start must not pass the build
     * (#219).
     * @throws IllegalArgumentException if {@code threads} is less than 1 (#227).
     */
    @Nonnull
    public List<Finding> scan(@Nonnull final Path root) throws InterruptedException, IOException {
        return scan(root, null);
    }

    /**
     * Scans the root like {@link #scan(Path)}, or only its staged files with their staged content (#236).
     *
     * @param staged The files staged below the root, or {@code null} to scan the working tree.
     */
    @Nonnull
    public List<Finding> scan(@Nonnull final Path root, @Nullable final StagedFiles staged)
            throws InterruptedException, IOException {
        return scanWithFailures(root, staged).findings();
    }

    /**
     * Findings and paths that could not be scanned in one run.
     */
    record ScanOutcome(List<Finding> findings, Set<Path> failedPaths) {
    }

    /**
     * Scans like {@link #scan(Path, StagedFiles)} and also returns the paths that could not be read or processed.
     */
    @Nonnull
    ScanOutcome scanWithFailures(@Nonnull final Path root, @Nullable final StagedFiles staged)
            throws InterruptedException, IOException {
        requirePositiveThreads(context.getEngine().getThreads());
        requireReadableDirectory(root);
        stats.markStarted();
        try {
            final Set<Path> failedPaths = ConcurrentHashMap.newKeySet();
            final var findings = scanRoot(root, staged, failedPaths);
            return new ScanOutcome(findings, Set.copyOf(failedPaths));
        } finally {
            stats.markFinished();
        }
    }

    /**
     * Discovers the files below the root, or takes the staged ones, and scans those that qualify.
     */
    @Nonnull
    private List<Finding> scanRoot(@Nonnull final Path root,
                                   @Nullable final StagedFiles staged,
                                   @Nonnull final Set<Path> failedPaths)
            throws InterruptedException, IOException {
        // Capture configuration on the main thread for thread safety.
        final var currentConfig = context;
        final var engineConfig = currentConfig.getEngine();

        // Tracked files decide whether an ignored file is really unexposed (#223), and Git decides which files
        // .gitignore ignores (#9); read once, before any evaluation.
        gitIgnoreService.loadGitState(root);
        // Suppressions reviewed in one place (#315); read once, before any file is scanned.
        suppressionFile.load(root);

        // Matched against the original file name, case-insensitively, so user regexes with upper-case letters such as
        // .*\.Designer\.cs match too (#227). Compiled once, before any file is checked.
        final var skipBinary = Pattern.compile(engineConfig.getSkipBinaryRegex(), Pattern.CASE_INSENSITIVE
            | Pattern.UNICODE_CASE);

        final List<Candidate> candidates = new ArrayList<>();
        // Walk the filesystem, or take the staged files, and identify candidate files.
        final var discoveredPaths = staged == null ? discover(root, failedPaths) : stagedPaths(root, staged);
        log.info("Discovered " + discoveredPaths.size() + (staged == null ? " files..." : " staged files..."));
        for (final var path : discoveredPaths) {
            stats.recordDiscovery();
            final var size = scanSize(path, skipBinary, staged, failedPaths);
            if (size >= 0) {
                // Counted as scanned in processFile, once the file has been analysed.
                candidates.add(new Candidate(path, size));
            }
        }

        final List<Finding> findings = new ArrayList<>();
        if (candidates.isEmpty()) {
            log.info("No files qualified to scan.");
        } else {
            log.info("Starting scan of " + candidates.size() + " files...");
            findings.addAll(runTasks(root, candidates, staged, engineConfig.getThreads(), failedPaths));
        }
        // Only now is it known which .facepalmignore entries matched a finding in any file.
        findings.addAll(suppressionFile.unusedEntries());
        return findings;
    }

    /**
     * Fails unless at least one scan thread is configured. Without this check, {@code -Dthreads=0} failed with a bare
     * {@code IllegalArgumentException} that did not name the parameter (#227).
     */
    static void requirePositiveThreads(final int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be at least 1, but was " + threads);
        }
    }

    /**
     * Fails unless the root exists and is a readable directory. Without this check, a mistyped or unreadable
     * {@code root} only logged a warning, scanned nothing and passed the build.
     */
    static void requireReadableDirectory(@Nonnull final Path root) throws IOException {
        if (!Files.exists(root)) {
            throw new NoSuchFileException(root.toString(), null, "Scan root does not exist");
        }
        if (!Files.isDirectory(root)) {
            throw new NotDirectoryException(root + ": Scan root is not a directory");
        }
        if (!Files.isReadable(root) || !Files.isExecutable(root)) {
            throw new AccessDeniedException(root.toString(), null, "Scan root is not readable");
        }
    }

    /**
     * A file that qualifies for scanning, with its size (on disk, or of its staged content).
     */
    private record Candidate(Path path, long size) {
    }

    /**
     * Runs the file tasks on a thread pool and collects their findings.
     */
    @Nonnull
    private List<Finding> runTasks(@Nonnull final Path root,
                                   @Nonnull final List<Candidate> candidates,
                                   @Nullable final StagedFiles staged,
                                   final int threads,
                                   @Nonnull final Set<Path> failedPaths)
            throws InterruptedException {

        // The files in flight share half of the heap, whatever the number of threads (#17).
        final var budget = MemoryBudget.forHeap(Runtime.getRuntime().maxMemory());
        // Initialize thread pool for parallel processing.
        final var executor = Executors.newFixedThreadPool(threads);
        try {
            final CompletionService<List<Finding>> service = new ExecutorCompletionService<>(executor);
            final Map<Future<List<Finding>>, Path> pendingPaths = new HashMap<>();
            for (final var candidate : candidates) {
                pendingPaths.put(service.submit(() -> processFile(root, candidate, staged, budget, failedPaths)),
                    candidate.path());
            }

            final List<Finding> allFindings = new ArrayList<>();
            while (!pendingPaths.isEmpty()) {
                final var completed = service.take();
                final var path = pendingPaths.remove(completed);
                try {
                    allFindings.addAll(completed.get());
                } catch (ExecutionException e) {
                    // processFile handles its own failures; this only covers errors such as OutOfMemoryError.
                    if (e.getCause() instanceof OutOfMemoryError) {
                        log.warn("Not enough memory to scan " + path + ": raise the maximum heap (-Xmx, MAVEN_OPTS), "
                            + "or lower threads or maxFileSizeBytes. The build fails unless failOnScanError is false.");
                    } else {
                        log.warn("Error processing file " + path + ": " + e.getCause(), e.getCause());
                    }
                    recordFailure(path, ExclusionReason.PROCESSING_ERROR, failedPaths);
                }
            }
            return allFindings;
        } catch (InterruptedException e) {
            // Restore the interrupt flag and abort: a partial result must not pass the build silently.
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            // Shutdown the executor and await completion.
            executor.shutdownNow();
        }
    }

    /**
     * Collects regular files below the root and loads every {@code .gitignore} found on the way, in one walk.
     * Directories listed in {@code skipDirs} are not entered at all, and
     * unreadable files or directories are logged and skipped instead of aborting the scan.
     *
     * <p>
     * Exclusions match only directories inside the scan root, so folders above the project (e.g. a checkout under
     * {@code /build/...}) and file names never exclude anything. Dotfiles such as {@code .env} are scanned; VCS and IDE
     * directories are excluded through {@code skipDirs}. Build output names ({@link EngineConfig#BUILD_OUTPUT_DIRS})
     * match only directly under a module root: the scan root or a directory with a build descriptor
     * ({@link #MODULE_DESCRIPTORS}).
     */
    @Nonnull
    private List<Path> discover(@Nonnull final Path root, @Nonnull final Set<Path> failedPaths) throws IOException {
        final var engineConfig = context.getEngine();
        final var skipDirs = effectiveSkipDirs();
        final List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {

            @Override
            public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                if (isSkipDir(dir)) {
                    if (engineConfig.isShowSkipped()) {
                        log.debug("Skipping excluded directory: " + dir);
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                // Follows symbolic links to files, like the previous Files.walk + Files::isRegularFile.
                if (attrs.isRegularFile() || Files.isRegularFile(file)) {
                    // Load ignore rules in the same walk (no separate walk for .gitignore files). All rules are
                    // loaded before any file is evaluated, because evaluation starts after the walk.
                    if (GITIGNORE.equals(Objects.toString(file.getFileName(), ""))) {
                        gitIgnoreService.load(file);
                    }
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path file, final IOException exc) {
                // An unreadable directory fails before preVisitDirectory is called; excluded ones stay silent.
                if (isSkipDir(file)) {
                    return FileVisitResult.CONTINUE;
                }
                log.warn("Skipping unreadable path " + file + ": " + exc.getMessage());
                recordFailure(file, ExclusionReason.IO_ERROR, failedPaths);
                return FileVisitResult.CONTINUE;
            }

            private boolean isSkipDir(final Path dir) {
                return engineConfig.getExcludedModuleDirectories().contains(dir)
                    || ScannerEngine.isSkipDir(root, dir, skipDirs);
            }
        });
        return files;
    }

    /**
     * The staged files that are not in a skipped directory, with the same {@code skipDirs} rules as the walk of a full
     * scan. Their {@code .gitignore} rules come from Git (tracked files are never ignored anyway).
     */
    @Nonnull
    private List<Path> stagedPaths(@Nonnull final Path root, @Nonnull final StagedFiles staged) {
        final var skipDirs = effectiveSkipDirs();
        final List<Path> files = new ArrayList<>();
        for (final var path : staged.paths()) {
            Path skipped = null;
            for (var dir = path.getParent(); dir != null && dir.startsWith(root) && !dir.equals(root); dir = dir
                .getParent()) {
                if (isSkipDir(root, dir, skipDirs)) {
                    skipped = dir;
                }
            }
            if (skipped == null) {
                files.add(path);
            } else if (context.getEngine().isShowSkipped()) {
                log.debug("Skipping staged file in excluded directory " + skipped + ": " + path);
            }
        }
        return files;
    }

    /**
     * Returns the effective skip directories, and warns once if {@code skipDirs} replaces the defaults (#258).
     */
    @Nonnull
    private Set<String> effectiveSkipDirs() {
        final var engineConfig = context.getEngine();
        final var skipDirs = engineConfig.getSkipDirs();
        if (engineConfig.isSkipDirsReplacingDefaults()) {
            log.warn(SKIP_DIRS_DEPRECATION);
        }
        log.debug("Effective skip directories: " + new TreeSet<>(skipDirs));
        return skipDirs;
    }

    /**
     * Whether a directory inside the root is skipped. Build output (target, build, out, dist) only directly under a
     * module root: source packages with these names, such as {@code com/acme/build}, are scanned (#226). Other names
     * match at any depth.
     */
    private static boolean isSkipDir(@Nonnull final Path root,
                                     @Nonnull final Path dir,
                                     @Nonnull final Set<String> skipDirs) {
        final var fileName = dir.getFileName();
        if (dir.equals(root) || fileName == null) {
            return false;
        }
        final var name = fileName.toString();
        if (!skipDirs.contains(name)) {
            return false;
        }
        final var parent = dir.getParent();
        return !EngineConfig.BUILD_OUTPUT_DIRS.contains(name) || parent != null && isModuleRoot(root, parent);
    }

    private static boolean isModuleRoot(@Nonnull final Path root, @Nonnull final Path dir) {
        return dir.equals(root) || MODULE_DESCRIPTORS.stream().anyMatch(file -> Files.isRegularFile(dir.resolve(
            file)));
    }

    /**
     * Checks if a file qualifies for scanning based on size and type.
     *
     * @return The size of the file, or {@code -1} if it does not qualify.
     */
    private long scanSize(@Nonnull final Path path,
                          @Nonnull final Pattern skipBinary,
                          @Nullable final StagedFiles staged,
                          @Nonnull final Set<Path> failedPaths) {
        final var engineConfig = context.getEngine();

        // The suppression file lists suppressions, not content: its value entries would otherwise be found in it.
        if (suppressionFile.isSuppressionFile(path)) {
            if (engineConfig.isShowSkipped()) {
                log.debug("Skipping suppression file: " + path);
            }
            stats.recordExclusion(ExclusionReason.SUPPRESSION_FILE);
            return -1;
        }

        final var fileName = Objects.toString(path.getFileName(), "");
        // Skip binary and non-text assets to reduce noise.
        if (skipBinary.matcher(fileName).matches()) {
            if (engineConfig.isShowSkipped()) {
                log.debug("Skipping binary file: " + path);
            }
            stats.recordExclusion(ExclusionReason.BINARY_FILE);
            return -1;
        }

        try {
            // Skip large files to prevent OOM during regex matching.
            final var size = staged == null ? Files.size(path) : staged.size(path);
            if (size > engineConfig.getMaxFileSizeBytes()) {
                if (engineConfig.isShowSkipped()) {
                    log.debug("Skipping large file: " + path);
                }
                stats.recordExclusion(ExclusionReason.SIZE_EXCEEDED);
                return -1;
            }
            return size;
        } catch (IOException e) {
            log.error("Could not determine size for: " + path);
            recordFailure(path, ExclusionReason.IO_ERROR, failedPaths);
            return -1;
        }
    }

    /**
     * Executes the extraction, evaluation, and post-processing pipeline for a single file, within the memory budget.
     */
    @Nonnull
    private List<Finding> processFile(@Nonnull final Path root,
                                      @Nonnull final Candidate candidate,
                                      @Nullable final StagedFiles staged,
                                      @Nonnull final MemoryBudget budget,
                                      @Nonnull final Set<Path> failedPaths) throws InterruptedException {
        // Reserved before the file is read, released when its findings are done, also on OutOfMemoryError (#17).
        final var reserved = budget.acquire(candidate.size());
        try {
            return processFile(root, candidate.path(), staged, failedPaths);
        } finally {
            budget.release(reserved);
        }
    }

    /**
     * Executes the extraction, evaluation, and post-processing pipeline for a single file.
     */
    @Nonnull
    private List<Finding> processFile(@Nonnull final Path root,
                                      @Nonnull final Path path,
                                      @Nullable final StagedFiles staged,
                                      @Nonnull final Set<Path> failedPaths) {
        final var engineConfig = context.getEngine();

        if (engineConfig.isShowProcessed()) {
            log.debug("Processing file: " + path);
        }
        try {
            // Load file into memory, or its staged content (#236). Protected by the size limit in scanSize() and the
            // memory budget (#17).
            final var bytes = staged == null ? Files.readAllBytes(path) : staged.read(path);
            final var content = TextDecoder.decode(bytes);
            if (content == null) {
                if (engineConfig.isShowSkipped()) {
                    log.debug("Skipping " + path + " - binary content");
                }
                stats.recordExclusion(ExclusionReason.BINARY_FILE);
                return Collections.emptyList();
            }
            // Initialize file context for the scanning pipeline.
            final var context = new FileContext(path, root.relativize(path), content,
                Arrays.asList(content.split("\\R")));
            final List<Finding> fileFindings = new ArrayList<>();

            // Execute regex-based secret extraction.
            for (final var extractor : extractors) {
                fileFindings.addAll(extractor.extract(context));
            }

            // Refine findings using heuristic evaluators.
            for (final var finding : fileFindings) {
                for (final var evaluator : evaluators) {
                    evaluator.evaluate(finding, context);
                }
            }

            // Perform final file-level adjustments and deduplication.
            for (final var processor : fileProcessors) {
                processor.process(fileFindings, context);
            }

            // Last, on the final scores: .facepalmignore entries (#315) and inline facepalm:ignore markers (#12)
            // suppress findings, and unused markers are reported.
            suppressionFile.apply(fileFindings, context);
            fileFindings.addAll(inlineSuppressor.apply(fileFindings, context));

            // Counted only now: binary content, read errors and analysis failures are exclusions, not scans (#219).
            stats.recordScan(path, bytes.length);
            return fileFindings;
        } catch (RuntimeException e) {
            // A failing extractor, evaluator or post-processor must not silently drop the file: report it.
            log.warn("Failed to scan " + path + ": " + e, e);
            recordFailure(path, ExclusionReason.PROCESSING_ERROR, failedPaths);
            return Collections.emptyList();
        } catch (IOException e) {
            log.warn("Skipping unreadable file " + path + ": " + e.getMessage());
            recordFailure(path, ExclusionReason.IO_ERROR, failedPaths);
            return Collections.emptyList();
        }
    }

    private void recordFailure(final Path path, final ExclusionReason reason, final Set<Path> failedPaths) {
        stats.recordExclusion(reason);
        failedPaths.add(path);
    }
}
