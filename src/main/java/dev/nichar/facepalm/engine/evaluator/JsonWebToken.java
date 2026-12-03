/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.engine.evaluator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Nonnull;
import java.io.IOException;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

/**
 * The claims of a JSON Web Token that matter for scoring (#387), read without a key: the {@code alg} of the header and
 * the {@code exp} of the payload. A token that is expired or has no signature algorithm is no usable credential, as
 * sample tokens in API specs, HTTP client collections and docs usually are.
 */
final class JsonWebToken {

    /**
     * Longest value read as a token; a longer one is not decoded at all.
     */
    private static final int MAX_LENGTH = 16 * 1024;

    /**
     * Prefix of an {@code Authorization} header value before the token.
     */
    private static final String BEARER = "bearer ";

    /**
     * Parses the header and the payload. Thread-safe once configured.
     */
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Signature algorithm of the header, lower-cased, or empty if it has none.
     */
    private final String algorithm;

    /**
     * Expiry of the payload in seconds since the epoch, or {@code null} if it has none.
     */
    private final Long expiresAt;

    private JsonWebToken(final String algorithm, final Long expiresAt) {
        this.algorithm = algorithm;
        this.expiresAt = expiresAt;
    }

    /**
     * Reads the value as a token: three dot-separated base64url parts whose first two are JSON objects, the first with
     * an {@code alg}. A {@code Bearer} prefix is ignored. Anything else is not a token.
     */
    @Nonnull
    static Optional<JsonWebToken> parse(@Nonnull final String value) {
        var token = value.strip();
        if (token.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            token = token.substring(BEARER.length()).strip();
        }
        if (token.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        final var parts = token.split("\\.", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            final var header = object(parts[0]);
            final var payload = object(parts[1]);
            if (header == null || payload == null || !header.hasNonNull("alg")) {
                return Optional.empty();
            }
            return Optional.of(new JsonWebToken(header.get("alg").asText().toLowerCase(Locale.ROOT),
                expiry(payload.get("exp"))));
        } catch (IllegalArgumentException | IOException e) {
            // Not base64url or not JSON: no token.
            return Optional.empty();
        }
    }

    /**
     * Whether the header declares no signature ({@code "alg": "none"}): anyone can forge such a token.
     */
    boolean isUnsigned() {
        return "none".equals(algorithm);
    }

    /**
     * Whether the token has an expiry before the given time. A token without {@code exp} never expires.
     */
    boolean isExpiredAt(final long epochSeconds) {
        return expiresAt != null && expiresAt < epochSeconds;
    }

    /**
     * The JSON object of a base64url part, or {@code null} if the part is JSON but no object.
     */
    private static JsonNode object(@Nonnull final String part) throws IOException {
        final var node = JSON.readTree(Base64.getUrlDecoder().decode(part));
        return node != null && node.isObject() ? node : null;
    }

    /**
     * The {@code exp} claim as seconds, or {@code null} if it is missing or not a number.
     */
    private static Long expiry(final JsonNode exp) {
        return exp != null && exp.isNumber() ? exp.asLong() : null;
    }
}
