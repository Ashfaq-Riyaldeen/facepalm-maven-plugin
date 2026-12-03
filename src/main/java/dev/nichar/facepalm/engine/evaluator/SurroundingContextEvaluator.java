/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine.evaluator;

import dev.nichar.facepalm.FacepalmConfig;
import dev.nichar.facepalm.engine.FileContext;
import dev.nichar.facepalm.engine.Finding;
import jakarta.annotation.Nonnull;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

/**
 * Analyzes surrounding code for environment-specific keywords.
 * Identifies markers like "mock" or "prod" to refine threat confidence.
 */
@Named
@Singleton
class SurroundingContextEvaluator implements FindingEvaluator {

    /**
     * Compiled word pattern of each marker list, so a list is compiled once instead of twice per finding (#441). The
     * configuration has only a few lists (mock and production markers), so the cache stays small.
     */
    private static final Map<List<String>, Pattern> WORD_PATTERNS = new ConcurrentHashMap<>();

    /**
     * Markers that start a comment line, by file extension (lower case, with the dot): {@code #} in configuration and
     * scripts, {@code //}, {@code /*} and {@code *} in code, {@code <!--} in markup (#387).
     */
    private static final Map<String, List<String>> COMMENT_MARKERS = commentMarkers();

    /**
     * Extensions of YAML and JSON files, where a value under an example key is a sample (#387).
     */
    private static final Set<String> EXAMPLE_KEY_EXTENSIONS = Set.of(".yaml", ".yml", ".json");

    /**
     * A line whose key is {@code example}, {@code examples}, {@code x-example} or {@code default}, in YAML
     * ({@code example: ...}, {@code - example: ...}) or JSON ({@code "example": ...}). Possessive, so it runs in linear
     * time.
     */
    private static final Pattern EXAMPLE_KEY = Pattern.compile(
        "^[\\s{\\[,-]*+[\"']?(?:example|examples|x-example|default)[\"']?\\s*+:", Pattern.CASE_INSENSITIVE);

    @Inject
    private FacepalmConfig config;

    @Override
    public void evaluate(@Nonnull final Finding finding, @Nonnull final FileContext context) {
        final int idx = finding.getLineNumber() - 1;
        // Analyze a window of neighboring lines for environmental clues.
        // The secret itself is not context: "live" in an sk_live_ key says nothing about its surroundings (#225).
        var chunk = (context.getLineOrEmpty(idx - 1) + " " +
            context.getLineOrEmpty(idx) + " " +
            context.getLineOrEmpty(idx + 1)).toLowerCase(Locale.ROOT);
        if (!finding.getSecretValue().isEmpty()) {
            chunk = chunk.replace(finding.getSecretValue().toLowerCase(Locale.ROOT), " ");
        }

        final var conf = config.getEvaluators();
        // Reduce confidence if mock or test keywords are found in the immediate vicinity.
        if (containsWord(chunk, conf.getMockContextMarkers())) {
            finding.log("Mock Context Keywords Found", 0, -40);
        }
        // Increase risk if production-specific markers are present.
        if (containsWord(chunk, conf.getProdContextMarkers())) {
            finding.log("Production Context Keywords Found", 20, 0);
        }

        // A commented-out line usually holds a sample, and a value under an example key in an API spec is one (#387).
        // Discounts, not suppressions: a real secret in a comment or an example is still a leak.
        final var line = context.getLineOrEmpty(idx);
        final var extension = extension(context);
        if (isCommentLine(line, extension)) {
            finding.log("Commented-Out Line", 0, -40);
        }
        if (EXAMPLE_KEY_EXTENSIONS.contains(extension) && EXAMPLE_KEY.matcher(line).find()) {
            finding.log("Example Key", 0, -60);
        }
    }

    /**
     * Whether the line starts with a comment marker of the file type, after leading whitespace.
     */
    static boolean isCommentLine(@Nonnull final String line, @Nonnull final String extension) {
        final var stripped = line.stripLeading();
        return COMMENT_MARKERS.getOrDefault(extension, List.of()).stream().anyMatch(stripped::startsWith);
    }

    /**
     * Extension of the file, lower case with the dot; {@code .env} also for dotfiles such as {@code .env.local}.
     */
    @Nonnull
    static String extension(@Nonnull final FileContext context) {
        final var name = Objects.toString(context.getPath().getFileName(), "").toLowerCase(Locale.ROOT);
        if (name.startsWith(".env")) {
            return ".env";
        }
        final var dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot) : "";
    }

    @Nonnull
    private static Map<String, List<String>> commentMarkers() {
        final Map<String, List<String>> markers = new HashMap<>();
        for (final var extension : List.of(".env", ".yaml", ".yml", ".sh", ".bash", ".zsh", ".conf", ".cfg", ".toml",
            ".py", ".rb")) {
            markers.put(extension, List.of("#"));
        }
        markers.put(".properties", List.of("#", "!"));
        markers.put(".ini", List.of("#", ";"));
        for (final var extension : List.of(".java", ".kt", ".kts", ".groovy", ".gradle", ".scala", ".js", ".jsx",
            ".mjs",
            ".cjs", ".ts", ".tsx", ".go", ".c", ".h", ".cc", ".cpp", ".hpp", ".cs", ".swift", ".rs", ".php", ".dart")) {
            markers.put(extension, List.of("//", "/*", "*"));
        }
        for (final var extension : List.of(".xml", ".html", ".htm", ".md", ".markdown", ".xsd", ".wsdl")) {
            markers.put(extension, List.of("<!--"));
        }
        return Map.copyOf(markers);
    }

    /**
     * Whether any marker occurs as a whole word (#225): not inside a longer word ({@code deliver}) or a dotted name
     * such as a host ({@code smtp.example.com}). {@code _} and {@code -} separate words, so {@code PROD_DB_PASSWORD}
     * contains {@code prod}.
     */
    static boolean containsWord(@Nonnull final String text, @Nonnull final List<String> markers) {
        if (markers.isEmpty()) {
            return false;
        }
        return WORD_PATTERNS.computeIfAbsent(List.copyOf(markers), SurroundingContextEvaluator::wordPattern)
            .matcher(text)
            .find();
    }

    /**
     * Any of the markers, lower-cased, as a whole word.
     */
    @Nonnull
    private static Pattern wordPattern(@Nonnull final List<String> markers) {
        final var alternatives = markers.stream()
            .map(marker -> Pattern.quote(marker.toLowerCase(Locale.ROOT)))
            .collect(Collectors.joining("|"));
        return Pattern.compile("(?<![a-z0-9.])(?:" + alternatives + ")(?![a-z0-9.])");
    }
}
