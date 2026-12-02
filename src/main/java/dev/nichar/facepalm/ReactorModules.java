/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/** Maven-only discovery of modules that take responsibility for their own scans. */
final class ReactorModules {

    /** Build-scoped marker shared by parallel Maven sessions and plugin class loaders. */
    private static final String HINT_KEY = "dev.nichar.facepalm.reactorHint";

    /** Migration advice required while the legacy default remains in effect. */
    private static final String HINT = "Child modules are scanned again by the parent. Set "
        + "skipReactorModules=true to scan each file once. In 2.0.0 this is the default.";

    /** Ordered standard lifecycles; requesting a phase runs only its own lifecycle through that phase. */
    private static final List<List<String>> LIFECYCLES = List.of(
        List.of("validate", "initialize", "generate-sources", "process-sources", "generate-resources",
            "process-resources", "compile", "process-classes", "generate-test-sources", "process-test-sources",
            "generate-test-resources", "process-test-resources", "test-compile", "process-test-classes", "test",
            "prepare-package", "package", "pre-integration-test", "integration-test", "post-integration-test",
            "verify", "install", "deploy"),
        List.of("pre-clean", "clean", "post-clean"),
        List.of("pre-site", "site", "post-site", "site-deploy"));

    private ReactorModules() {
    }

    static Set<Path> exclusions(final MavenSession session,
                                final PluginDescriptor descriptor,
                                final Path root,
                                final Boolean enabled,
                                final boolean explicitRoot,
                                final Log log) {
        if (explicitRoot) {
            log.debug("Ignoring skipReactorModules because root is explicitly configured.");
            return Set.of();
        }
        if (session == null || session.getProjects() == null || Boolean.FALSE.equals(enabled)) {
            return Set.of();
        }
        final var scanning = session.getProjects().stream()
            .filter(project -> scans(session, descriptor, project, enabled != null)).toList();
        if (enabled == null) {
            if (scanning.size() > 1 && session.getRepositorySession().getData().set(HINT_KEY, null, Boolean.TRUE)) {
                log.warn(HINT);
            }
            return Set.of();
        }
        final var excluded = scanning.stream().map(project -> project.getBasedir().toPath().toAbsolutePath()
            .normalize())
            .filter(path -> !path.equals(root) && path.startsWith(root))
            .collect(Collectors.toUnmodifiableSet());
        log.debug("Excluded reactor module directories: " + excluded.stream().sorted().toList());
        return excluded;
    }

    private static boolean scans(final MavenSession session,
                                 final PluginDescriptor descriptor,
                                 final MavenProject project,
                                 final boolean requireReachedPhase) {
        if (project.getBasedir() == null) {
            return false;
        }
        final var plugin = project.getPlugin(descriptor.getGroupId() + ":" + descriptor.getArtifactId());
        if (plugin == null) {
            return false;
        }
        final var childSession = session.clone();
        childSession.setCurrentProject(project);
        final var evaluator = new PluginParameterExpressionEvaluator(childSession);
        for (final var execution : plugin.getExecutions()) {
            final var phase = execution.getPhase() == null ? "verify" : execution.getPhase();
            if (!execution.getGoals().contains("scan") || !reaches(session, phase, requireReachedPhase)) {
                continue;
            }
            final var configuration = Xpp3Dom.mergeXpp3Dom(
                execution.getConfiguration() == null ? new Xpp3Dom("configuration")
                    : new Xpp3Dom((Xpp3Dom) execution.getConfiguration()),
                (Xpp3Dom) plugin.getConfiguration());
            final var skip = configuration.getChild("skip");
            try {
                final var resolved = evaluator.evaluate(skip == null || skip.getValue() == null
                    ? "${facepalm.skip}"
                    : skip.getValue());
                // Unresolved expressions must not cause a silent coverage loss.
                if (resolved == null && (skip == null || skip.getValue() == null)
                    || resolved != null && "false".equalsIgnoreCase(resolved.toString().trim())) {
                    return true;
                }
            } catch (ExpressionEvaluationException e) {
                // Keep the parent scanning if the child's configuration cannot be evaluated.
                continue;
            }
        }
        return false;
    }

    private static boolean reaches(final MavenSession session,
                                   final String phase,
                                   final boolean requireReachedPhase) {
        final var goals = session.getGoals();
        if (goals == null && requireReachedPhase) {
            return false;
        }
        for (final var lifecycle : LIFECYCLES) {
            final var index = lifecycle.indexOf(phase);
            // The legacy hint counts bound scans, including builds invoked with a direct goal.
            if (index >= 0 && (!requireReachedPhase
                || goals.stream().anyMatch(goal -> lifecycle.indexOf(goal) >= index))) {
                return true;
            }
        }
        // Unknown tasks or phases cannot establish that another scan will cover the child's files.
        return false;
    }
}
