/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.pattern;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;
import java.util.regex.Pattern;

/** Immutable resolved list with a shared ASCII keyword automaton. No matcher state is shared between files. */
public final class CompiledPatterns extends AbstractList<SecretPattern> implements RandomAccess {
    private final List<SecretPattern> patterns;
    private final int[] transitions;
    private final long[] terminalMasks;
    private final long[] masks;

    private CompiledPatterns(final List<SecretPattern> patterns) {
        this.patterns = List.copyOf(patterns);
        final List<Node> nodes = new ArrayList<>();
        masks = new long[patterns.size()];
        nodes.add(new Node());
        int bit = 0;
        for (int index = 0; index < patterns.size(); index++) {
            final var pattern = patterns.get(index);
            // Never trust a name alone: a different regex with a built-in name must always run.
            if (pattern.isMultiLine() || !SecretPatternRegistry.DEFAULT_PATTERNS.contains(pattern)
                || (pattern.getPattern().flags() & Pattern.UNICODE_CASE) != 0 || bit >= Long.SIZE) {
                continue;
            }
            final var keywords = SecretPatternRegistry.KEYWORDS.get(pattern.getName());
            if (keywords == null || keywords.isEmpty()) {
                continue;
            }
            final long mask = 1L << bit++;
            masks[index] = mask;
            for (final var keyword : keywords) {
                int state = 0;
                for (int i = 0; i < keyword.length(); i++) {
                    final int character = keyword.charAt(i);
                    if (nodes.get(state).next[character] == 0) {
                        nodes.get(state).next[character] = nodes.size();
                        nodes.add(new Node());
                    }
                    state = nodes.get(state).next[character];
                }
                nodes.get(state).hits |= mask;
            }
        }
        final var queue = new ArrayDeque<Integer>();
        for (final int child : nodes.get(0).next) {
            if (child != 0) {
                queue.add(child);
            }
        }
        while (!queue.isEmpty()) {
            final var node = nodes.get(queue.remove());
            final var fallback = nodes.get(node.failure);
            node.hits |= fallback.hits;
            for (int character = 0; character < node.next.length; character++) {
                final int child = node.next[character];
                if (child == 0) {
                    node.next[character] = fallback.next[character];
                } else {
                    nodes.get(child).failure = fallback.next[character];
                    queue.add(child);
                }
            }
        }
        transitions = new int[nodes.size() * 128];
        terminalMasks = new long[nodes.size()];
        for (int index = 0; index < nodes.size(); index++) {
            final var node = nodes.get(index);
            for (int character = 0; character < 128; character++) {
                transitions[index * 128 + character] = node.next[character] * 128;
            }
            terminalMasks[index] = node.hits;
        }
    }

    /** Reuses a resolved snapshot, or compiles a caller-supplied list conservatively. */
    public static CompiledPatterns of(final List<SecretPattern> patterns) {
        return patterns instanceof CompiledPatterns compiled ? compiled : new CompiledPatterns(patterns);
    }

    /** Bit for this pattern, or zero for a detector that must always run. */
    public long mask(final int index) {
        return masks[index];
    }

    /** Returns all keyword candidates without allocating or changing UTF-16 positions. */
    public long candidates(final String line) {
        int state = 0;
        long hits = 0;
        for (int i = 0; i < line.length(); i++) {
            int character = line.charAt(i);
            if (character >= 'A' && character <= 'Z') {
                character += 'a' - 'A';
            }
            state = character < 128 ? transitions[state + character] : 0;
            hits |= terminalMasks[state / 128];
        }
        return hits;
    }

    @Override
    public SecretPattern get(final int index) {
        return patterns.get(index);
    }

    @Override
    public int size() {
        return patterns.size();
    }

    /** A node's completed transitions and inherited terminal mask, frozen after construction. */
    private static final class Node {
        private final int[] next = new int[128];
        private int failure;
        private long hits;
    }
}
