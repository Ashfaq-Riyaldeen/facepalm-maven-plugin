/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm.pattern;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

/**
 * Central registry for built-in secret detection patterns.
 * Defines "Gold Standard" signatures for cloud providers, databases, and AI platforms.
 *
 * @author Nikolas Charalambidis
 * @since 1.0.0
 */
@UtilityClass
@SuppressFBWarnings(value = "REDOS", justification = "Bounded optional groups only. RegexSecretExtractorFuzzTest and ClusterFuzzLite run every default pattern on random input with a timeout.")
public class SecretPatternRegistry {

    /**
     * {@code user:password} part of a database connection URI. Both parts are bounded and exclude the delimiters
     * ({@code :} in the user, {@code @} in both), so a long line without {@code @} is rejected in linear time instead
     * of
     * backtracking quadratically.
     */
    private static final String DB_CREDENTIALS = "[^/\\s:@]{1,256}:[^/\\s@]{1,256}";

    /**
     * Up to three separated segments after a keyword, so names such as {@code STRIPE_SECRET_KEY},
     * {@code AWS_SECRET_ACCESS_KEY} or {@code SENDGRID_API_KEY_ID} match. Segments that describe metadata of a
     * secret ({@code SECRET_NAME}, {@code token.ttl}) do not.
     */
    private static final String KEYWORD_SUFFIX = "(?:[_.-](?!(?:name|path|file|type|url|uri|header|ttl|expiry|expires|"
        + "timeout|validity|length|prefix|ref|location|enabled)(?![A-Za-z0-9]))[A-Za-z0-9]+){0,3}";

    /**
     * Argument that names a secret instead of containing one, quoted or not: {@code UPPER_SNAKE} with at least one
     * underscore ({@code GITHUB_TOKEN}), a dotted key ({@code spring.datasource.password}) or a camelCase identifier of
     * letters only ({@code userDetails}). Random secrets mix letters and digits and match none of these.
     * <p>
     * Repeated groups here and in {@link #CALLEE} and {@link #METHOD_CALL} are bounded to 16 repetitions: Java's regex
     * engine recurses once per repetition of a group, so an unbounded group overflows the stack on a long line such as
     * {@code token=f(A_B, C_D, ...)} with thousands of arguments, and the whole file is dropped (#243). The runs and
     * groups are possessive: a name is always followed by a delimiter ({@code ,}, {@code )}, {@code (} or whitespace),
     * so giving characters back never helps, and the patterns using it are case-insensitive, which turns the camelCase
     * part into "letters split into up to 17 runs" and backtracks exponentially without possessive quantifiers.
     */
    private static final String NAME_ARGUMENT = "['\"]?+(?:[A-Z][A-Z0-9]*+(?:_[A-Z0-9]++){1,16}+|[a-z][a-z0-9-]*+(?:\\.[a-z][a-z0-9-]*+){1,16}+|[a-z]++(?:[A-Z][a-z]++){0,16}+)['\"]?+";

    /**
     * Optional quote: patterns match on the raw line (#211), so a quoted key ({@code "password": ...}) or a quoted
     * value ({@code = "..."}) has a quote where the unquoted form has none.
     */
    private static final String QUOTE = "['\"]?";

    /**
     * Optional opening quote of a value: as {@link #QUOTE}, the {@code """} or {@code '''} of a text block (Java,
     * Kotlin, Python), optionally after a string prefix ({@code r"}, {@code f'}, {@code b"}, {@code rb"} in Python,
     * {@code @"}, {@code $"} in C#), or a Rust raw string ({@code r#"}). Without the prefix the value would start at
     * the prefix and end at the quote, and the secret after it would be lost (#211).
     */
    private static final String OPENING_QUOTE = "(?:(?:[rRbBuUfF]{1,2}+|[@$]{1,2}+)?(?:\"\"\"|'''|['\"])|r#{1,3}+\")?";

    /**
     * Method or function name, optionally qualified ({@code getenv}, {@code env.getProperty}, {@code $svc.issue}).
     * Possessive for the same reason as {@link #NAME_ARGUMENT}: it is always followed by {@code (}.
     */
    private static final String CALLEE = "[A-Za-z_$][\\w$]*+(?:\\.[A-Za-z_$][\\w$]*+){0,16}+";

    /**
     * Call whose arguments are only names: {@code getSecret()}, {@code env.getProperty(STRIPE_WEBHOOK_SECRET)},
     * {@code jwt.generateToken(userDetails)}, with one level of nesting
     * ({@code Objects.requireNonNull(System.getenv(GITHUB_TOKEN))}). Such code reads a secret instead of containing
     * one. A call with a literal secret argument ({@code wrap("Zq8vLm3N...")}) is not matched and stays detected. A
     * name may be quoted ({@code getenv("GITHUB_TOKEN")}), as {@link #NAME_ARGUMENT} allows.
     */
    private static final String METHOD_CALL;

    static {
        final var names = "(?:" + NAME_ARGUMENT + "(?:\\s*,\\s*" + NAME_ARGUMENT + "){0,16})?";
        final var argument = "(?:" + CALLEE + "\\(\\s*" + names + "\\s*\\)|" + NAME_ARGUMENT + ")";
        METHOD_CALL = CALLEE + "\\(\\s*(?:" + argument + "(?:\\s*,\\s*" + argument + "){0,16})?\\s*\\)";
    }

    /**
     * Immutable list of default patterns used by the scanner.
     * Gaps between a keyword and the secret are bounded (e.g. {@code .{0,100}?}), never {@code .*}: an unbounded gap
     * makes matching quadratic on long lines such as minified JavaScript.
     * Ordered from high-confidence specific signatures to generic fallback patterns.
     */
    public static final List<SecretPattern> DEFAULT_PATTERNS = List.of(
        // Cloud & Infrastructure Providers
        // Risk 90: a match is a real key ID by format, so it reaches ERROR on its own (#206). AKIA is a long-term key,
        // ASIA a temporary (STS) key (#224).
        new SecretPattern("AWS Access Key", Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), 90, 95, false),
        new SecretPattern("AWS Secret Key", Pattern.compile(
            "(?i)aws_(?:secret|access|key)[\\w.-]{0,30}" + QUOTE + "\\s*[=:]\\s*" + QUOTE + "([^\\s'\"]{40})"),
            85, 80, false),
        new SecretPattern("Google API Key", Pattern.compile("\\bAIza[0-9A-Za-z\\-_]{35}\\b"), 60, 90, false),
        new SecretPattern("Firebase Key", Pattern.compile("AAAA[A-Za-z0-9_\\-]{7}:[A-Za-z0-9_\\-]{140,}"), 75, 95,
            false),
        new SecretPattern("Heroku API Key", Pattern.compile(
            "(?i)heroku.{0,100}?[=:]\\s*" + QUOTE
                + "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})"),
            70,
            85, false),
        // The capture continues past the 32 characters of an OpenAI key to the end of a longer base64 key, such as an
        // Azure Storage AccountKey, so the whole key is reported and masked (#218).
        // Storage keys (AccountKey, AZURE_STORAGE_KEY) are left to "Azure Storage Account Key", so each is reported
        // once (#224).
        new SecretPattern("Azure OpenAI Key", Pattern.compile(
            "(?i)(?:azure|openai).{0,100}?(?<!account)(?<!storage[_.-]?)key.{0,10}[=:]\\s*" + QUOTE
                + "([a-zA-Z0-9]{32}[A-Za-z0-9+/]*+={0,2})"), 80, 85, false),
        // 64-byte storage account key, base64: 86 characters and "==". As AccountKey in a connection string or in a
        // storage key variable such as AZURE_STORAGE_KEY or storageAccountKey (#224).
        new SecretPattern("Azure Storage Account Key", Pattern.compile(
            "(?i)(?:AccountKey|storage[_.-]?(?:account[_.-]?)?key)" + QUOTE + "\\s*[=:]\\s*" + QUOTE
                + "([A-Za-z0-9+/]{86}==)"), 85, 95, false),

        // Database Connection Strings
        new SecretPattern("MongoDB Connection", Pattern.compile("(?i)mongodb(?:\\+srv)?://(" + DB_CREDENTIALS + ")@"),
            90,
            95, false),
        new SecretPattern("PostgreSQL Connection", Pattern.compile("(?i)postgres(?:ql)?://(" + DB_CREDENTIALS + ")@"),
            90,
            95, false),
        new SecretPattern("MySQL Connection", Pattern.compile("(?i)mysql://(" + DB_CREDENTIALS + ")@"), 90, 95, false),
        new SecretPattern("Redis Password", Pattern.compile("(?i)redis://[^/\\s:@]{0,256}:([^/\\s@]{1,256})@"), 80, 90,
            false),
        new SecretPattern("SQL Server Password", Pattern.compile(
            "(?i)(?:sql[_-]?server|mssql).{0,100}?password" + QUOTE + "\\s*[=:]\\s*" + OPENING_QUOTE + value("\\s;",
                8)),
            80, 85, false),

        // AI & LLM Providers (High Risk)
        // Project, service account and admin keys; their body is base64url, so it contains "-" and "_" (#224).
        new SecretPattern("OpenAI Project Key", Pattern.compile(
            "\\bsk-(?:proj|svcacct|admin)-[A-Za-z0-9_\\-]{48,}+"), 90, 100, false),
        new SecretPattern("OpenAI API Key", Pattern.compile("\\bsk-[A-Za-z0-9]{48}\\b"), 80, 90, false),
        new SecretPattern("Anthropic API Key", Pattern.compile("sk-ant-api03-[A-Za-z0-9_\\-]{93,95}"), 85, 100, false),
        new SecretPattern("HuggingFace Token", Pattern.compile("hf_[A-Za-z0-9]{34}"), 75, 95, false),
        new SecretPattern("Replicate API Token", Pattern.compile("r8_[A-Za-z0-9]{30,40}"), 75, 95, false),
        new SecretPattern("Cohere API Key", Pattern.compile(
            "\\b[cC]ohere[_-]?api[_-]?key.{0,10}[=:]\\s*" + QUOTE + "([A-Za-z0-9]{40})"), 75, 90, false),
        new SecretPattern("Mistral API Key", Pattern.compile(
            "\\b[mM]istral[_-]?api[_-]?key.{0,10}[=:]\\s*" + QUOTE + "([A-Za-z0-9]{32})"), 75, 90, false),
        new SecretPattern("Groq API Key", Pattern.compile("gsk_[A-Za-z0-9]{52}"), 80, 95, false),

        // Payments & Finance
        new SecretPattern("Stripe Live Secret", Pattern.compile("sk_live_[0-9a-zA-Z]{24,}"), 85, 95, false),
        new SecretPattern("Stripe Test Secret", Pattern.compile("sk_test_[0-9a-zA-Z]{24,}"), 30, 95, false),

        // VCS & Collaboration
        new SecretPattern("GitHub Fine-Grained Token", Pattern.compile("github_pat_[0-9A-Za-z_]{82,}"), 85, 100, false),
        // Personal (ghp_), OAuth (gho_), user-to-server (ghu_), server-to-server (ghs_) and refresh (ghr_) tokens
        // (#224).
        new SecretPattern("GitHub Token", Pattern.compile("gh[pousr]_[0-9A-Za-z]{36}"), 80, 100, false),
        new SecretPattern("GitLab Token", Pattern.compile("glpat-[0-9a-zA-Z\\-_]{20}"), 85, 100, false),
        // No upper bound: current Slack tokens exceed 48 characters, and a cut token was reported and masked only in
        // part (#218).
        new SecretPattern("Slack Token", Pattern.compile("xox[baprs]-[0-9a-zA-Z-]{10,}+"), 75, 95, false),
        // Whole tokens only: without boundaries both fired inside identifiers and hashes, such as class="TASK0123..."
        // or request-key-0123... (#224). Mailgun also excludes a preceding "-" or "_", which \\b does not.
        new SecretPattern("Twilio API Key", Pattern.compile("\\bSK[0-9a-fA-F]{32}\\b"), 70, 90, false),
        new SecretPattern("Mailgun API Key", Pattern.compile("(?<![A-Za-z0-9_\\-])key-[0-9a-zA-Z]{32}\\b"), 70, 90,
            false),

        // Webhooks
        new SecretPattern("Slack Webhook", Pattern.compile(
            "https://hooks\\.slack\\.com/services/T[A-Z0-9]{8}/B[A-Z0-9]{8}/[A-Za-z0-9]{24}"), 80, 100, false),
        new SecretPattern("Discord Webhook", Pattern.compile(
            "https://discord\\.com/api/webhooks/[0-9]{18,19}/[A-Za-z0-9\\-_]{68}"), 70, 100, false),

        // Cryptographic Keys
        // Any PEM/PGP private key label (PKCS#8, ENCRYPTED, RSA, EC, DSA, OPENSSH, PGP ... BLOCK); END must match
        // BEGIN. The body runs to the next "-----", which must start the END line: a lazy ".*?" made every BEGIN
        // without a matching END scan to the end of the file, quadratic in the number of such headers (#243). Single
        // dashes in the body (legacy "Proc-Type"/"DEK-Info" headers) are allowed; the group is bounded and its runs
        // possessive, so it neither backtracks nor overflows the stack.
        new SecretPattern("Private Key Block", Pattern.compile(
            "-----BEGIN ((?:[A-Z0-9]+ ){0,4}PRIVATE KEY(?: BLOCK)?)-----(?:[^-]++|-(?!----)){0,64}+-----END \\1-----"),
            100, 100, true),

        // Generic & Fallback Patterns
        new SecretPattern("Basic Auth Header", Pattern.compile(
            "(?i)Authorization" + QUOTE + ":\\s*" + QUOTE + "Basic\\s+(?!\\{\\{|\\$\\{)([A-Za-z0-9+/=]{20,})"), 60, 75,
            false),
        // A token starts at most 5 characters into a base64url run: otherwise every "eyJ" inside a long run without a
        // dot scans to the end of the run, which is quadratic (#243). The 5 characters keep tokens after an encoded or
        // escaped separator such as "%3D", "%20", "\n" or "=", which end in a run character.
        new SecretPattern("JWT Token", Pattern.compile(
            "(?<![A-Za-z0-9_\\-]{6})eyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9._\\-]{10,}\\.[A-Za-z0-9._\\-]{10,}"), 30, 40,
            false),
        new SecretPattern("Generic API Key Assignment", genericAssignment(
            "(?:api[_-]?key|secret|token|client[_-]?secret)" + KEYWORD_SUFFIX, 16), 65, 70, false),
        new SecretPattern("Generic Password Assignment", genericAssignment(
            "(?:password|passwd|pwd|(?<![a-z])pass(?:phrase)?)", 8), 50, 40, false));

    /** Mandatory literal alternatives for each built-in; a hit only permits the regex to run. */
    static final Map<String, List<String>> KEYWORDS = Map.ofEntries(
        Map.entry("AWS Access Key", List.of("akia", "asia")),
        Map.entry("AWS Secret Key", List.of("aws_")),
        Map.entry("Google API Key", List.of("aiza")),
        Map.entry("Firebase Key", List.of("aaaa")),
        Map.entry("Heroku API Key", List.of("heroku")),
        Map.entry("Azure OpenAI Key", List.of("azure", "openai")),
        Map.entry("Azure Storage Account Key", List.of("accountkey", "storage")),
        Map.entry("MongoDB Connection", List.of("mongodb")),
        Map.entry("PostgreSQL Connection", List.of("postgres")),
        Map.entry("MySQL Connection", List.of("mysql")),
        Map.entry("Redis Password", List.of("redis")),
        Map.entry("SQL Server Password", List.of("password")),
        Map.entry("OpenAI Project Key", List.of("sk-")),
        Map.entry("OpenAI API Key", List.of("sk-")),
        Map.entry("Anthropic API Key", List.of("sk-ant-api03-")),
        Map.entry("HuggingFace Token", List.of("hf_")),
        Map.entry("Replicate API Token", List.of("r8_")),
        Map.entry("Cohere API Key", List.of("cohere")),
        Map.entry("Mistral API Key", List.of("mistral")),
        Map.entry("Groq API Key", List.of("gsk_")),
        Map.entry("Stripe Live Secret", List.of("sk_live_")),
        Map.entry("Stripe Test Secret", List.of("sk_test_")),
        Map.entry("GitHub Fine-Grained Token", List.of("github_pat_")),
        Map.entry("GitHub Token", List.of("ghp_", "gho_", "ghu_", "ghs_", "ghr_")),
        Map.entry("GitLab Token", List.of("glpat-")),
        Map.entry("Slack Token", List.of("xoxb-", "xoxa-", "xoxp-", "xoxr-", "xoxs-")),
        Map.entry("Twilio API Key", List.of("sk")),
        Map.entry("Mailgun API Key", List.of("key-")),
        Map.entry("Slack Webhook", List.of("hooks.slack.com")),
        Map.entry("Discord Webhook", List.of("discord.com/api/webhooks/")),
        Map.entry("Private Key Block", List.of("-----begin ")),
        Map.entry("Basic Auth Header", List.of("authorization")),
        Map.entry("JWT Token", List.of("eyj")),
        Map.entry("Generic API Key Assignment", List.of("apikey", "api_key", "api-key", "secret", "token")),
        Map.entry("Generic Password Assignment", List.of("pass", "pwd")));

    /**
     * Builds a generic pattern that captures a value of at least {@code minLength} characters assigned to the
     * keyword in one of three forms, each with its own capture group:
     * <ol>
     * <li>assignment: {@code keyword=value} or {@code keyword: value};</li>
     * <li>XML element, as in Maven {@code settings.xml}: {@code <keyword>value</keyword>}, also with a prefix such
     * as {@code <db.password>} or {@code <keystorePassword>};</li>
     * <li>XML attribute pair: {@code name="keyword" value="value"}, as in {@code <property name=... value=.../>}.</li>
     * </ol>
     * Placeholders ({@code ${...}}, {@code {{...}}}) and calls that only read a secret are excluded in every form.
     * The extractor matches on the raw line (#211), so the key and the value may be quoted ({@code "password": "..."},
     * {@code 'password': '...'}); it reports the first group that participated in the match.
     */
    private static Pattern genericAssignment(final String keyword, final int minLength) {
        final var notReference = "(?!\\{\\{|\\$\\{|" + METHOD_CALL + ")";
        final var length = "{" + minLength + ",}";
        final var xmlNamePrefix = "[\\w.-]{0,64}?";
        return Pattern.compile("(?i)" + keyword + QUOTE + "\\s*[=:]\\s*" + OPENING_QUOTE + notReference
            + value("\\s}", minLength) + QUOTE
            + "|<" + xmlNamePrefix + keyword + ">\\s*" + notReference + "([^<\\s]" + length + ")\\s*</"
            + "|\\bname=['\"]?" + xmlNamePrefix + keyword + "['\"]?\\s[^<>]{0,100}?\\bvalue=['\"]?" + notReference
            + value("\\s>/", minLength, "|/(?!>)") + "(?=['\"]|/?>|\\s|$)");
    }

    /**
     * Capture group of a value of at least {@code minLength} characters on the raw line: runs of characters other than
     * quotes, backslashes and {@code excluded}, plus the escapes that belong to a quoted value ({@code \"},
     * {@code \'}, doubled {@code ''} and {@code ""}). Quotes used to be stripped before matching, so such values were
     * detected; matching on the raw line must not lose them (#211). The group repeats once per run or escape, not per
     * character, and the length check is a bounded lookahead, so a long value cannot overflow the stack (#243).
     *
     * @param excluded Regex character class content that ends the value, such as {@code \\s;}.
     */
    private static String value(final String excluded, final int minLength) {
        return value(excluded, minLength, "");
    }

    /**
     * As {@link #value(String, int)}, with further units inside the value: {@code |/(?!>)} keeps a {@code /} that
     * {@code excluded} lists, unless it starts {@code />}, so an unquoted XML attribute value ends before {@code />}.
     */
    private static String value(final String excluded, final int minLength, final String extraUnits) {
        final var plain = "[^'\"\\\\" + excluded + "]";
        // A doubled quote is an escape only between value characters: at the end it closes a """ text block.
        final var escape = "\\\\.|(?:''|\"\")(?=" + plain + ")" + extraUnits;
        return "((?=(?:" + escape + "|" + plain + "){" + minLength + "})(?:" + plain + "++|\\\\.)(?:" + plain + "++|"
            + escape + ")*+)";
    }
}
