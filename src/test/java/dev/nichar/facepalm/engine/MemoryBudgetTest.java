/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The memory budget of the files in flight (#17).
 */
class MemoryBudgetTest {

    /**
     * Bytes per permit.
     */
    private static final int KIB = 1024;

    /**
     * Runs the reservation that has to wait.
     */
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopExecutor() {
        executor.shutdownNow();
    }

    @Test
    void a_file_reserves_its_estimated_footprint() {
        final var budget = new MemoryBudget(1024L * KIB * KIB);

        assertThat(budget.permitsFor(0)).isEqualTo((int) (MemoryBudget.HEAP_PER_FILE / KIB));
        assertThat(budget.permitsFor(1024L * KIB)).isEqualTo(
            (int) ((MemoryBudget.HEAP_PER_FILE_BYTE * 1024L * KIB + MemoryBudget.HEAP_PER_FILE) / KIB));
    }

    @Test
    void the_budget_is_a_share_of_the_maximum_heap() {
        assertThat(MemoryBudget.forHeap(256L * KIB * KIB).totalPermits())
            .isEqualTo((int) (256L * KIB * MemoryBudget.HEAP_SHARE));
    }

    /**
     * A file larger than the whole budget reserves all of it, so it runs alone instead of waiting forever.
     */
    @Test
    void a_file_larger_than_the_budget_reserves_all_of_it() throws Exception {
        final var budget = new MemoryBudget(100L * KIB);

        final var reserved = budget.acquire(1024L * KIB * KIB);

        assertThat(reserved).isEqualTo(100);
        assertThat(budget.availablePermits()).isZero();
        budget.release(reserved);
        assertThat(budget.availablePermits()).isEqualTo(100);
    }

    /**
     * A file that does not fit next to the files in flight waits until one of them is done.
     */
    @Test
    void a_file_waits_until_it_fits() throws Exception {
        final var budget = new MemoryBudget(1000L * KIB);
        final var size = 100L * KIB; // 600 KiB plus the fixed 64 KiB: two such files do not fit.
        final var first = budget.acquire(size);

        final var second = executor.submit(() -> budget.acquire(size));

        assertThatThrownBy(() -> second.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        budget.release(first);
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(first);
    }
}
