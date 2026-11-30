/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The files staged for the next commit, below a directory, with their staged content (#236). A pre-commit hook scans
 * these instead of the working tree: a secret that was staged and then removed from the working copy is still
 * committed, and an unstaged change is not.
 * <p>
 * The list comes from {@code git diff --cached --raw}: added, copied, modified and renamed files, with the id of the
 * staged blob. Deleted files are not scanned, nor are submodules (gitlinks). Renames are listed as additions of the
 * new path.
 * <p>
 * Git runs a constant number of times, whatever the number of files (#436): one {@code git cat-file --batch-check}
 * gives every size when the list is built, and one {@code git cat-file --batch} process, started on the first
 * {@link #read(Path)} and shared by all threads, serves the contents. {@link #close()} stops that process.
 */
public final class StagedFiles implements Closeable {

    /**
     * Longest time one Git command may take.
     */
    private static final long GIT_TIMEOUT_SECONDS = 60;

    /**
     * Mode of a submodule entry (gitlink): it points to a commit of another repository, not to content.
     */
    private static final String GITLINK_MODE = "160000";

    /**
     * Number of fields in the {@code --raw} header of one entry: {@code :oldmode newmode oldblob newblob status}.
     */
    private static final int RAW_HEADER_FIELDS = 5;

    /**
     * Number of fields in a {@code git cat-file --batch-check} line of an existing object: {@code id type size}.
     */
    private static final int BATCH_CHECK_FIELDS = 3;

    /**
     * Longest header line accepted from {@code git cat-file --batch}; a real one is {@code <id> blob <size>}.
     */
    private static final int MAX_HEADER_LENGTH = 1024;

    /**
     * Largest content a Java array can hold; a larger staged blob cannot be read into memory.
     */
    private static final long MAX_CONTENT_LENGTH = Integer.MAX_VALUE - 8L;

    /**
     * Directory the files are listed for; Git commands run in it.
     */
    private final Path root;

    /**
     * Git executable, {@code git} unless a test replaces it.
     */
    private final String git;

    /**
     * Staged blob id of each file, by its absolute path, in Git's order.
     */
    private final Map<Path, String> blobs;

    /**
     * Size of the content of each staged blob, by blob id.
     */
    private final Map<String, Long> sizes;

    /**
     * Guards the {@code git cat-file --batch} process: one request and its answer at a time.
     */
    private final Object batchLock = new Object();

    /**
     * The {@code git cat-file --batch} process, or {@code null} before the first read and after {@link #close()}.
     */
    @Nullable
    private Batch batch;

    private StagedFiles(final Path root,
                        final String git,
                        final Map<Path, String> blobs,
                        final Map<String, Long> sizes) {
        this.root = root;
        this.git = git;
        this.blobs = blobs;
        this.sizes = sizes;
    }

    /**
     * Lists the files staged below the directory.
     *
     * @throws IOException if Git is not on the {@code PATH}, the directory is not in a Git work tree, or Git fails
     */
    @Nonnull
    public static StagedFiles of(@Nonnull final Path root) throws IOException, InterruptedException {
        return of(root, "git");
    }

    @Nonnull
    static StagedFiles of(@Nonnull final Path root, @Nonnull final String git)
            throws IOException, InterruptedException {
        final var inWorkTree = new String(run(root, git, null, "rev-parse", "--is-inside-work-tree"),
            StandardCharsets.UTF_8).strip();
        if (!"true".equals(inWorkTree)) {
            throw new IOException("Not a Git work tree: " + root + ". --staged needs a Git repository.");
        }
        // --relative: paths below and relative to the scanned directory. -z: NUL-separated and never quoted.
        final var raw = new String(run(root, git, null, "diff", "--cached", "--raw", "-z", "--no-renames",
            "--diff-filter=ACMR", "--relative", "--no-abbrev"), StandardCharsets.UTF_8);
        final var blobs = parse(root, raw);
        return new StagedFiles(root, git, blobs, sizes(root, git, blobs.values()));
    }

    /**
     * Sizes of the blobs, from one {@code git cat-file --batch-check} that reads the ids from a temporary file.
     *
     * @throws IOException if Git fails or does not know one of the blobs
     */
    @Nonnull
    private static Map<String, Long> sizes(@Nonnull final Path root,
                                           @Nonnull final String git,
                                           @Nonnull final Collection<String> ids)
            throws IOException, InterruptedException {
        final Map<String, Long> sizes = new HashMap<>();
        if (ids.isEmpty()) {
            return sizes;
        }
        final var input = Files.createTempFile("facepalm-git", ".in");
        try {
            Files.writeString(input, String.join("\n", new LinkedHashSet<>(ids)) + "\n", StandardCharsets.US_ASCII);
            final var output = new String(run(root, git, input, "cat-file", "--batch-check"),
                StandardCharsets.US_ASCII);
            for (final var line : output.split("\n")) {
                final var fields = line.strip().split(" ");
                if (fields.length != BATCH_CHECK_FIELDS || !"blob".equals(fields[1])) {
                    throw new IOException("Unexpected staged object: " + line.strip());
                }
                sizes.put(fields[0], Long.parseLong(fields[2]));
            }
        } catch (NumberFormatException e) {
            throw new IOException("Unexpected size of a staged blob: " + e.getMessage(), e);
        } finally {
            Files.deleteIfExists(input);
        }
        return sizes;
    }

    /**
     * Parses {@code git diff --raw -z} output: per file, a header {@code :oldmode newmode oldblob newblob status}
     * and the path, each followed by NUL (with {@code --no-renames} there is one path per entry).
     */
    @Nonnull
    static Map<Path, String> parse(@Nonnull final Path root, @Nonnull final String raw) {
        final Map<Path, String> blobs = new LinkedHashMap<>();
        final var fields = raw.split("\0");
        for (int i = 0; i + 1 < fields.length; i += 2) {
            final var header = fields[i].substring(1).split(" ");
            if (header.length == RAW_HEADER_FIELDS && !GITLINK_MODE.equals(header[1])) {
                blobs.put(root.resolve(fields[i + 1]).normalize(), header[3]);
            }
        }
        return blobs;
    }

    /**
     * The staged files, as absolute paths below the directory.
     */
    @Nonnull
    public List<Path> paths() {
        return Collections.unmodifiableList(new ArrayList<>(blobs.keySet()));
    }

    /**
     * Size of the staged content of the file.
     */
    public long size(@Nonnull final Path file) throws IOException {
        return size(file, blob(file));
    }

    /**
     * Staged content of the file, from the shared {@code git cat-file --batch} process. Safe to call from several
     * threads; the requests are answered one at a time.
     */
    @Nonnull
    public byte[] read(@Nonnull final Path file) throws IOException {
        final var blob = blob(file);
        final var size = size(file, blob);
        if (size > MAX_CONTENT_LENGTH) {
            throw new IOException("Staged content too large to read: " + file);
        }
        synchronized (batchLock) {
            if (batch == null) {
                batch = startBatch();
            }
            final var current = batch;
            current.requests().write((blob + "\n").getBytes(StandardCharsets.US_ASCII));
            current.requests().flush();
            final var header = readHeader(current.answers());
            if (!header.equals(blob + " blob " + size)) {
                throw new IOException("Unexpected answer of git cat-file for " + file + ": " + header);
            }
            final var content = current.answers().readNBytes((int) size);
            if (content.length != size || current.answers().read() != '\n') {
                throw new IOException("Truncated staged content of " + file);
            }
            return content;
        }
    }

    /**
     * Stops the {@code git cat-file --batch} process, if a read started it: closing its input ends it.
     */
    @Override
    public void close() {
        synchronized (batchLock) {
            final var current = batch;
            if (current == null) {
                return;
            }
            batch = null;
            try {
                current.requests().close();
                if (!current.process().waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    current.process().destroyForcibly();
                }
            } catch (IOException e) {
                current.process().destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                current.process().destroyForcibly();
            }
        }
    }

    private long size(@Nonnull final Path file, @Nonnull final String blob) throws IOException {
        final var size = sizes.get(blob);
        if (size == null) {
            throw new IOException("No staged size of " + file);
        }
        return size;
    }

    /**
     * Starts the {@code git cat-file --batch} process; the caller holds {@link #batchLock}.
     */
    @Nonnull
    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "A fixed git subcommand run without a shell; the blob ids go to its standard input.")
    private Batch startBatch() throws IOException {
        final Process process;
        try {
            process = new ProcessBuilder(command(git, "cat-file", "--batch"))
                .directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        } catch (IOException e) {
            throw new IOException("--staged needs git on the PATH: " + e.getMessage(), e);
        }
        return new Batch(process, process.getOutputStream(), new BufferedInputStream(process.getInputStream()));
    }

    /**
     * Reads one header line of {@code git cat-file --batch}, without the newline; the caller holds
     * {@link #batchLock}.
     */
    @Nonnull
    private String readHeader(@Nonnull final InputStream answers) throws IOException {
        final var header = new ByteArrayOutputStream();
        for (int next = answers.read(); next != '\n'; next = answers.read()) {
            if (next < 0) {
                throw new IOException("git cat-file ended unexpectedly in " + root);
            }
            if (header.size() >= MAX_HEADER_LENGTH) {
                throw new IOException("Unexpected answer of git cat-file in " + root);
            }
            header.write(next);
        }
        return header.toString(StandardCharsets.US_ASCII);
    }

    @Nonnull
    private String blob(@Nonnull final Path file) throws IOException {
        final var blob = blobs.get(file);
        if (blob == null) {
            throw new IOException("Not staged: " + file);
        }
        return blob;
    }

    /**
     * Runs a Git command in the directory and returns its standard output. The output goes to a temporary file, so a
     * large output cannot block the process on a full pipe; the standard input comes from a file, if given.
     *
     * @throws IOException if Git is not on the {@code PATH}, or the command fails or times out
     */
    @Nonnull
    @SuppressFBWarnings(value = "COMMAND_INJECTION", justification = "Fixed git subcommands run without a shell; blob ids from git itself go to the standard input.")
    private static byte[] run(@Nonnull final Path root,
                              @Nonnull final String git,
                              @Nullable final Path input,
                              @Nonnull final String... args)
            throws IOException, InterruptedException {
        final var output = Files.createTempFile("facepalm-git", ".out");
        try {
            final var builder = new ProcessBuilder(command(git, args))
                .directory(root.toFile())
                .redirectOutput(output.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
            if (input != null) {
                builder.redirectInput(input.toFile());
            }
            final Process process;
            try {
                process = builder.start();
            } catch (IOException e) {
                throw new IOException("--staged needs git on the PATH: " + e.getMessage(), e);
            }
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("git " + args[0] + " timed out in " + root);
            }
            if (process.exitValue() != 0) {
                throw new IOException("Not a Git work tree, or git " + args[0] + " failed in " + root);
            }
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /**
     * The Git command line. {@code core.fsmonitor=false}: the scanned repository's configuration must not make Git
     * run a program.
     */
    @Nonnull
    private static List<String> command(@Nonnull final String git, @Nonnull final String... args) {
        final var command = new ArrayList<String>();
        command.addAll(List.of(git, "-c", "core.fsmonitor=false"));
        command.addAll(List.of(args));
        return command;
    }

    /**
     * A running {@code git cat-file --batch}: its standard input takes one blob id per line, its standard output
     * answers each with a header line, the content and a newline.
     */
    private record Batch(@Nonnull Process process, @Nonnull OutputStream requests, @Nonnull InputStream answers) {
    }
}
