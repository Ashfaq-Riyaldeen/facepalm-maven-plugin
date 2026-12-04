/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import static dev.nichar.facepalm.configurator.CommaSeparatedConfigurator.COMMA_SEPARATED_CONFIGURATOR;

import com.google.inject.Guice;
import dev.nichar.facepalm.config.CommaSeparatedValues;
import dev.nichar.facepalm.config.EngineConfig;
import dev.nichar.facepalm.config.EvaluatorConfig;
import dev.nichar.facepalm.config.PatternConfig;
import dev.nichar.facepalm.config.PostProcessorConfig;
import dev.nichar.facepalm.config.ScoringConfig;
import dev.nichar.facepalm.engine.FacepalmLog;
import dev.nichar.facepalm.engine.FacepalmRunner;
import dev.nichar.facepalm.engine.ScanFailedException;
import dev.nichar.facepalm.engine.ScoringStrategy;
import dev.nichar.facepalm.module.FacepalmConfigModule;
import dev.nichar.facepalm.module.FacepalmLogModule;
import dev.nichar.facepalm.module.MavenFacepalmLog;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.io.File;
import java.util.Properties;
import java.util.Set;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.eclipse.sisu.space.BeanScanning;
import org.eclipse.sisu.space.SpaceModule;
import org.eclipse.sisu.space.URLClassSpace;
import org.eclipse.sisu.wire.WireModule;

/**
 * Entry point for security scans during the {@code verify} phase.
 * Bootstraps the Guice engine and executes the scanning pipeline.
 */
@Mojo(name = "scan", defaultPhase = LifecyclePhase.VERIFY, threadSafe = true, configurator = COMMA_SEPARATED_CONFIGURATOR)
public class FacepalmMojo extends AbstractMojo {

    /**
     * Metadata about the current plugin execution.
     */
    @Parameter(defaultValue = "${plugin}", readonly = true)
    private PluginDescriptor pluginDescriptor;

    /**
     * Maven project base directory.
     */
    @Parameter(defaultValue = "${project.basedir}", readonly = true)
    private File baseDir;

    /**
     * Build output directory for reports and artifacts.
     */
    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File outputDirectory;

    /**
     * Target directory for the security scan.
     */
    @Parameter(property = "root")
    private File root;

    /** Current selected reactor, including effective project configuration. */
    @Parameter(defaultValue = "${session}", readonly = true)
    private MavenSession session;

    /** Source and execution ID of this scan, including direct command-line invocations. */
    @Parameter(defaultValue = "${mojoExecution}", readonly = true)
    private MojoExecution mojoExecution;

    /** Opt in to scanning child reactor modules only in their own scan executions. */
    @Parameter(property = "skipReactorModules")
    private Boolean skipReactorModules;

    /**
     * Thread pool size for parallel scanning. Defaults to CPU count.
     */
    @Parameter(property = "threads")
    private Integer threads;

    /**
     * Fail-safe limit for file sizes. Prevents memory exhaustion.
     */
    @Parameter(property = "maxFileSizeBytes", defaultValue = "5242880")
    private long maxFileSizeBytes;

    /**
     * Filter for binary files and non-text assets.
     */
    @Parameter(property = "skipBinaryRegex", defaultValue = ".*\\.(png|jpg|jpeg|gif|pdf|zip|jar|class|tar|gz|exe|dll)$")
    private String skipBinaryRegex;

    /**
     * User-defined exclusions for the scanner.
     */
    @Parameter(property = "skipDirs")
    private Set<String> skipDirs;

    /**
     * Whether {@code skipDirs} adds to the default skip directories ({@code true}) or replaces them ({@code false}).
     * Not set: {@code skipDirs} replaces the defaults, with a deprecation warning (#258).
     */
    @Parameter(property = "useDefaultSkipDirs")
    private Boolean useDefaultSkipDirs;

    /**
     * Log successfully analyzed files.
     */
    @Parameter(property = "showProcessed", defaultValue = "false")
    private boolean showProcessed;

    /**
     * Log files skipped by filters.
     */
    @Parameter(property = "showSkipped", defaultValue = "false")
    private boolean showSkipped;

    /**
     * Honor suppressions: inline {@code facepalm:ignore} and {@code facepalm:ignore-next-line} markers (#12) and the
     * {@code .facepalmignore} file at the scan root (#315). {@code false} reports every finding as if neither existed,
     * for audits in CI.
     */
    @Parameter(property = "facepalm.suppressions", defaultValue = "true")
    private boolean suppressions;

    /**
     * Strategy used to combine risk and confidence into a final score.
     */
    @Parameter(property = "scoring.strategy", defaultValue = "WEIGHTED_QUADRATIC")
    private ScoringStrategy scoringStrategy;

    /**
     * Minimum score to trigger a critical failure.
     */
    @Parameter(property = "errorThreshold", defaultValue = "80")
    private int errorThreshold;

    /**
     * Minimum score to trigger a warning.
     */
    @Parameter(property = "warningThreshold", defaultValue = "40")
    private int warningThreshold;

    /**
     * Verbose logging for scoring decisions.
     */
    @Parameter(property = "showScoring", defaultValue = "false")
    private boolean showScoring;

    /**
     * Statistics for scan coverage and exclusions.
     */
    @Parameter(property = "showDetails", defaultValue = "false")
    private boolean showDetails;

    /**
     * Stop the build on high-risk findings.
     */
    @Parameter(property = "failOnError", defaultValue = "true")
    private boolean failOnError;

    /**
     * Stop the build on moderate-risk findings.
     */
    @Parameter(property = "failOnWarnings", defaultValue = "false")
    private boolean failOnWarnings;

    /**
     * Fail the build if any path could not be read or processed during the scan. On by default (#17); set it to
     * {@code false} to log a warning and continue instead.
     */
    @Parameter(property = "failOnScanError", defaultValue = "true")
    private boolean failOnScanError;

    /**
     * Logic for evaluating leak legitimacy.
     */
    @Parameter
    private EvaluatorConfig evaluators = new EvaluatorConfig();

    /**
     * Additional detection patterns and explicit exclusions by name.
     */
    @Parameter
    private PatternConfig patterns = new PatternConfig();

    /**
     * Logic for noise reduction and deduplication.
     */
    @Parameter
    private PostProcessorConfig postProcessing = new PostProcessorConfig();

    /**
     * Skip the scan, for example in a single module of a multi-module build.
     */
    @Parameter(property = "facepalm.skip", defaultValue = "false")
    private boolean skip;

    /** Finding report formats to generate. */
    @Parameter(property = "formats", defaultValue = "json")
    private Set<String> formats;

    /** Explicit command-line properties take precedence over literal POM format configuration. */
    @Parameter(defaultValue = "${session.userProperties}", readonly = true)
    private Properties userProperties;

    static Set<String> reportFormats(final Set<String> configured, final Properties properties) {
        return properties != null && properties.containsKey("formats")
            ? CommaSeparatedValues.split(properties.getProperty("formats"))
            : configured;
    }

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("Skipping Facepalm scan (facepalm.skip=true).");
            return;
        }
        validatePatterns(patterns);

        // Map Maven parameters to internal configuration.
        final var engine = new EngineConfig(threads, maxFileSizeBytes, skipBinaryRegex, skipDirs, useDefaultSkipDirs,
            showProcessed, showSkipped, suppressions);
        engine.setFailOnScanError(failOnScanError);
        engine.setExcludedModuleDirectories(ReactorModules.exclusions(session, pluginDescriptor, mojoExecution,
            baseDir.toPath().toAbsolutePath().normalize(), skipReactorModules, root != null, getLog()));
        final var scoring = new ScoringConfig(scoringStrategy, errorThreshold, warningThreshold, showScoring,
            showDetails, failOnError, failOnWarnings);
        final var effectiveConfig = new FacepalmConfig(engine, scoring, evaluators, postProcessing, patterns);
        effectiveConfig.setFormats(reportFormats(formats, userProperties));

        // Discover components using Sisu indexing.
        final var space = new URLClassSpace(getClass().getClassLoader());

        // Initialize the Guice container.
        final var injector = Guice.createInjector(
            new WireModule(
                // Use pre-compiled JSR330 metadata for rapid startup.
                new SpaceModule(space, BeanScanning.INDEX),
                // Bridge Maven Log and state into the container.
                new FacepalmLogModule(new MavenFacepalmLog(getLog())),
                new FacepalmConfigModule(effectiveConfig)));

        // Inject components manually since Maven handles Mojo instantiation.
        final var runner = injector.getInstance(FacepalmRunner.class);
        final var config = injector.getInstance(FacepalmConfig.class);
        final var log = injector.getInstance(FacepalmLog.class);

        if (runner == null || config == null || log == null) {
            throw new MojoExecutionException("Facepalm Mojo initialization failed: " +
                "runner=" + runner + ", config=" + config + ", log=" + log);
        }

        log.info("Starting facepalm-maven-plugin " + pluginDescriptor.getVersion());

        // Normalize the target scan path.
        final var rootFile = root != null ? root : baseDir;
        final var rootPath = rootFile.toPath().toAbsolutePath().normalize();

        try {
            runner.run(rootPath, outputDirectory.toPath(), pluginDescriptor.getVersion());
        } catch (ScanFailedException e) {
            // The configured scan policy failed the build.
            throw new MojoFailureException(e.getMessage(), e);
        } catch (Exception e) {
            throw executionFailure(e);
        }
    }

    /** Validates the effective registry before any files are scanned. */
    static void validatePatterns(@Nullable final PatternConfig patterns) throws MojoExecutionException {
        if (patterns != null) {
            try {
                patterns.getOverrides();
            } catch (IllegalArgumentException e) {
                throw executionFailure(e);
            }
        }
    }

    /**
     * Wraps an unexpected scan error so that the build error states its cause (e.g. an invalid
     * {@code skipBinaryRegex} or an unwritable output directory) without rerunning Maven with {@code -e}.
     */
    @Nonnull
    static MojoExecutionException executionFailure(@Nonnull final Exception e) {
        final var reason = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
        return new MojoExecutionException("Facepalm scan failed: " + reason, e);
    }
}
