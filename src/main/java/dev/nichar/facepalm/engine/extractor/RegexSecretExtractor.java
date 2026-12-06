/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine.extractor;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.engine.FileContext;
import dev.nichar.facepalm.engine.Finding;
import dev.nichar.facepalm.pattern.CompiledPatterns;
import dev.nichar.facepalm.pattern.SecretPattern;
import jakarta.annotation.Nonnull;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

/**
 * Scans file content using regular expressions to identify potential secrets.
 * Supports single-line matching and multi-line blocks like PEM certificates.
 */
@Named
@Singleton
public class RegexSecretExtractor implements SecretExtractor {

    @Inject
    private FacepalmConfig config;

    @Nonnull
    @Override
    public List<Finding> extract(@Nonnull final FileContext context) {
        return extract(context, true);
    }

    /** Exhaustive path is retained as the differential-test oracle. */
    List<Finding> extract(@Nonnull final FileContext context, final boolean prefilter) {
        final List<Finding> findings = new ArrayList<>();
        final Set<String> localDedup = new HashSet<>();
        final var activePatterns = CompiledPatterns.of(config.getPatterns().getOverrides());
        final long[] masks = new long[activePatterns.size()];

        boolean alwaysRun = false;

        // At most one matcher per single-line pattern for the whole file, created on its first candidate line.
        // Reset for every later candidate (#441): a new matcher per line
        // and pattern allocated about 220 bytes per scanned byte. Multi-line patterns are matched on the whole content
        // below.
        final List<SecretPattern> singleLinePatterns = new ArrayList<>(activePatterns.size());
        final List<Matcher> matchers = new ArrayList<>(activePatterns.size());
        for (int index = 0; index < activePatterns.size(); index++) {
            final var sp = activePatterns.get(index);
            if (!sp.isMultiLine()) {
                masks[matchers.size()] = activePatterns.mask(index);
                alwaysRun |= activePatterns.mask(index) == 0;
                singleLinePatterns.add(sp);
                matchers.add(null);
            }
        }

        // Single-Line Scanning.
        final var lines = context.getLines();
        for (int i = 0; i < lines.size(); i++) {
            final var rawLine = lines.get(i);
            final long candidates = prefilter ? activePatterns.candidates(rawLine) : -1L;
            if (candidates == 0 && !alwaysRun) {
                continue;
            }

            // Collect every capture of the line first, so the snippet masks all of them, including values whose
            // finding is dropped as a duplicate (#218). Patterns match on the raw line (#211): quotes stay visible,
            // and a capture's position is its position in the snippet. Created on the first capture: most lines have
            // none.
            List<Capture> captures = null;
            for (int p = 0; p < matchers.size(); p++) {
                if (masks[p] != 0 && (masks[p] & candidates) == 0) {
                    continue;
                }
                var m = matchers.get(p);
                if (m == null) {
                    m = singleLinePatterns.get(p).getPattern().matcher(rawLine);
                    matchers.set(p, m);
                } else {
                    m.reset(rawLine);
                }
                while (m.find()) {
                    final var group = secretGroup(m);
                    final var start = m.start(group);
                    // A capture never spans two quoted values (#276).
                    final var end = SnippetMasker.firstPlainQuote(rawLine, start, m.end(group));
                    final var value = trimTrailingDelimiters(rawLine.substring(start, end));
                    if (!value.isEmpty()) {
                        if (captures == null) {
                            captures = new ArrayList<>();
                        }
                        captures.add(new Capture(singleLinePatterns.get(p), value, start, start + value.length()));
                    }
                }
            }
            if (captures == null) {
                continue;
            }

            final List<int[]> spans = captures.stream()
                .map(capture -> new int[] {
                    capture.start(), capture.end() })
                .toList();
            for (int c = 0; c < captures.size(); c++) {
                if (isShadowed(captures, c)) {
                    continue;
                }
                final var capture = captures.get(c);
                final var snippet = SnippetMasker.snippet(rawLine, spans, spans.get(c));
                registerFinding(findings, localDedup, context, capture.pattern(), capture.value(), i + 1, snippet);
            }
        }

        // Multi-Line Block Scanning (e.g., PEM certificates).
        // Built lazily on the first multi-line match, then shared by all patterns for this file.
        LineIndex lineIndex = null;
        for (final var sp : activePatterns) {
            if (!sp.isMultiLine()) {
                continue;
            }
            // Scan the entire file as a continuous block for multi-line patterns.
            final var matcher = sp.getPattern().matcher(context.getFullContent());
            while (matcher.find()) {
                final var secretValue = matcher.group();
                if (lineIndex == null) {
                    lineIndex = new LineIndex(context.getFullContent());
                }
                // Map character offset to its 1-based line number.
                final var lineNum = lineIndex.lineNumberAt(matcher.start());
                registerFinding(findings, localDedup, context, sp, secretValue, lineNum, "[MULTI-LINE BLOCK]");
            }
        }
        return mostSpecificPerValue(findings);
    }

    /**
     * Returns true if another capture on the line overlaps this one and comes from a more specific pattern: a higher
     * base confidence, or the same confidence and an earlier pattern. A generic assignment pattern then does not
     * report the value of an AWS key or a Slack token a second time (#290).
     */
    private static boolean isShadowed(@Nonnull final List<Capture> captures, final int index) {
        final var capture = captures.get(index);
        for (int other = 0; other < captures.size(); other++) {
            final var candidate = captures.get(other);
            if (other == index || candidate.start() >= capture.end() || capture.start() >= candidate.end()) {
                continue;
            }
            final var confidence = candidate.pattern().getBaseConfidence();
            final var ownConfidence = capture.pattern().getBaseConfidence();
            if (confidence > ownConfidence || confidence == ownConfidence && other < index) {
                return true;
            }
        }
        return false;
    }

    /**
     * Keeps one finding per secret value in the file: the one from the pattern with the highest base confidence, or the
     * first of equally confident ones (#290). The order of the findings is kept.
     */
    @Nonnull
    private static List<Finding> mostSpecificPerValue(@Nonnull final List<Finding> findings) {
        final Map<String, Finding> best = new HashMap<>();
        for (final var finding : findings) {
            best.merge(finding.getSecretValue(), finding,
                (kept, next) -> next.getConfidenceScore() > kept.getConfidenceScore() ? next : kept);
        }
        return findings.stream().filter(finding -> best.get(finding.getSecretValue()) == finding).toList();
    }

    /**
     * Returns the first capture group that participated in the match; otherwise the full match. An optional group
     * such as {@code (foo)?bar} can match without group 1, which must not yield a {@code null} secret, and a pattern
     * with alternatives ({@code a=(x)|<a>(y)</a>}) captures the value in the group of the alternative that matched.
     */
    @Nonnull
    static String secretValue(@Nonnull final Matcher matcher) {
        return matcher.group(secretGroup(matcher));
    }

    /**
     * Index of the first capture group that participated in the match, or {@code 0} (the full match) if none did.
     */
    private static int secretGroup(@Nonnull final Matcher matcher) {
        for (int group = 1; group <= matcher.groupCount(); group++) {
            if (matcher.start(group) >= 0) {
                return group;
            }
        }
        return 0;
    }

    /**
     * Removes the code around a value that a broad capture such as {@code [^'"\s}]{8,}} takes along: trailing
     * {@code ;} and {@code ,} ({@code password = "..." ;}, JSON {@code "password": "...",}) and closing parentheses
     * without a matching opening one ({@code connect(password=...)}).
     */
    @Nonnull
    static String trimTrailingDelimiters(@Nonnull final String value) {
        var end = value.length();
        var unmatchedClosing = 0;
        for (int i = 0; i < end; i++) {
            if (value.charAt(i) == '(') {
                unmatchedClosing--;
            } else if (value.charAt(i) == ')') {
                unmatchedClosing++;
            }
        }
        while (end > 0) {
            final var last = value.charAt(end - 1);
            if (last == ';' || last == ',') {
                end--;
            } else if (last == ')' && unmatchedClosing > 0) {
                unmatchedClosing--;
                end--;
            } else {
                break;
            }
        }
        return value.substring(0, end);
    }

    /**
     * Value captured by a single-line pattern and its span on the raw line.
     */
    private record Capture(SecretPattern pattern, String value, int start, int end) {
    }

    /**
     * Initializes and registers a discovery finding if it passes local deduplication.
     *
     * @param snippet The source line with every secret on it masked, or a placeholder for multi-line blocks.
     */
    private void registerFinding(@Nonnull final List<Finding> findings,
                                 @Nonnull final Set<String> dedup,
                                 @Nonnull final FileContext ctx,
                                 @Nonnull final SecretPattern sp,
                                 @Nonnull final String value,
                                 final int lineNum,
                                 @Nonnull final String snippet) {

        // Use pattern name and secret value for file-level deduplication: one finding per file for the same secret
        // value to reduce noise. The set holds the hash of every finding of the file, so no search of the findings is
        // needed (#441).
        final var hash = hashString(sp.getName() + value);
        if (dedup.add(hash)) {
            final var f = Finding.builder()
                .patternName(sp.getName())
                .deduplicationHash(hash)
                .secretValue(value)
                .lineNumber(lineNum)
                .context(ctx)
                .contextSnippet(snippet.trim())
                .riskScore(0)
                .confidenceScore(0)
                .build();
            f.log("Base Pattern Match", sp.getBaseRisk(), sp.getBaseConfidence());
            findings.add(f);
        }
    }

    /**
     * Generates a unique SHA-256 fingerprint for a discovery finding.
     */
    private String hashString(@Nonnull final String input) {
        try {
            final var messageDigest = MessageDigest.getInstance("SHA-256");
            // Lower-case hex, as the reports have always shown it.
            return HexFormat.of().formatHex(messageDigest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            return String.valueOf(input.hashCode());
        }
    }
}
