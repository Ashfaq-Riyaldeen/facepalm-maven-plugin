/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import java.util.concurrent.Semaphore;

/**
 * Bounds the heap that the files being scanned take at the same time (#17). A file in flight needs several times its
 * size: its bytes, the decoded content, the line strings and the matching. With many threads and large files, the scan
 * threads together needed more than the heap, files failed with {@code OutOfMemoryError} and were skipped.
 * <p>
 * Each file reserves its estimated footprint before it is read and releases it when it is done; a thread waits while
 * the budget is used up. A file larger than the whole budget reserves all of it and runs alone. The semaphore is fair,
 * so a large file is not starved by a stream of small ones. Findings stay the same; only the order of the work changes.
 */
final class MemoryBudget {

    /**
     * Heap a file takes while it is scanned, per byte of the file: its bytes, the content decoded through a char
     * buffer, the line strings and the line list, with room for the matching.
     */
    static final int HEAP_PER_FILE_BYTE = 6;

    /**
     * Heap a file takes regardless of its size: its context, findings and per-file structures.
     */
    static final long HEAP_PER_FILE = 64 * 1024L;

    /**
     * Share of the maximum heap that files in flight may take; the rest is for the container, the patterns, the
     * findings of finished files and garbage-collection headroom.
     */
    static final double HEAP_SHARE = 0.5;

    /**
     * Bytes per permit, so the {@code int} permits of the semaphore cover heaps up to 2 TiB.
     */
    private static final int UNIT = 1024;

    /**
     * Permits of the whole budget.
     */
    private final int total;

    /**
     * Permits not reserved by a file in flight.
     */
    private final Semaphore available;

    /**
     * A budget of the given number of bytes, at least one permit.
     */
    MemoryBudget(final long bytes) {
        this.total = (int) Math.max(1, Math.min(Integer.MAX_VALUE, bytes / UNIT));
        this.available = new Semaphore(total, true);
    }

    /**
     * The budget for a heap of the given maximum size ({@link Runtime#maxMemory()}).
     */
    static MemoryBudget forHeap(final long maxHeapBytes) {
        return new MemoryBudget((long) (maxHeapBytes * HEAP_SHARE));
    }

    /**
     * Permits a file of the given size reserves: its estimated footprint, but never more than the whole budget.
     */
    int permitsFor(final long fileSize) {
        final var bytes = Math.max(0, fileSize) * HEAP_PER_FILE_BYTE + HEAP_PER_FILE;
        return (int) Math.min(total, Math.max(1, (bytes + UNIT - 1) / UNIT));
    }

    /**
     * Waits until a file of the given size fits the budget and reserves its footprint.
     *
     * @return The permits to {@link #release(int)} when the file is done.
     */
    int acquire(final long fileSize) throws InterruptedException {
        final var reserved = permitsFor(fileSize);
        available.acquire(reserved);
        return reserved;
    }

    /**
     * Returns the permits a file reserved.
     */
    void release(final int reserved) {
        available.release(reserved);
    }

    /**
     * Permits not reserved at the moment.
     */
    int availablePermits() {
        return available.availablePermits();
    }

    /**
     * Permits of the whole budget.
     */
    int totalPermits() {
        return total;
    }
}
